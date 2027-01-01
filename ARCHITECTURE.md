[← Back to README](README.md)

# Architecture

Shared design of all five ports. Per-file detail: `<platform>/DEVELOPMENT.md`.

## Layers

Native per platform (Java, C#, C, Swift), no shared runtime:

1. WebView shell: persistent profile, host policy, downloads.
2. Cache/crawl control: settings, menu, crawler workers, priority queue.
3. Offline store: TSV index, content-addressed payloads, zstd/gzip, eviction.

Duplication is deliberate (platform WebView, installer, UI conventions; small apps); parity is manual, see [MAINTENANCE.md](MAINTENANCE.md#sync-the-shared-apple-sources). Apple shared files are not symlinked/frameworked: each XcodeGen project compiles its own folder, and symlinks break Windows checkouts. Audited: keep flat per-platform layout.

## Layer 1: WebView shell

Single WebView + menus on `https://elms.sti.edu/`.

- Profile: cookies, local storage, HTTP cache persist; Entra ID login once per device.
- Host policy: `elms.sti.edu`, `*.sti.edu`, Microsoft login hosts stay in-app; else system browser. Openable schemes: `http`/`https` (+ `mailto` on Windows; + `mailto`/`tel`/`sms` elsewhere); others ignored. No handler -> dialog with URL, **Copy link** and (web links) **Open inside the app**; never automatic.
- `target="_blank"`/`window.open()` load in the main WebView (one cookie jar).
- Downloads: platform default (Android download manager, WebView2 default, Linux Downloads folder, Apple `WKDownload`).
- Failed navigation -> offline panel with Retry; canceled navigation is not a failure.

## Layer 2: crawler

In-app background worker walking the site with the logged-in session, feeding the store.

- Start: manual ("Cache site") or auto on dashboard after login (`auto_crawl`, default off; Android also requires charging or battery >= 15%). `wifi_only` pauses on non-allowed transports; only Android lets manual starts bypass it (explicit consent).
- Frontier: priority queue (course content, messages, notifications, to-do, calendar, files, finished courses, rest), deduped by canonical URL hash.
- Fetch: same-site `*.sti.edu` only; `https` only on Android/Linux, also `http` on Windows/Apple; cookies only to `*.sti.edu`; 750 ms politeness delay; 30 s back-off on 429/503 (Linux/Apple drop a URL after 3 retries; Android/Windows requeue uncapped); skip logout/delete URLs; caps 20000 pages / 100000 seen (Android/Apple low-memory: 4000/15000, longer delay).
- Session expiry: fetch ending on a Microsoft login or `/log_in` URL stops the crawl. One active session per account: another login kicks the app; cache kept, later crawl resumes.
- Incremental: cached URLs not re-downloaded, links still walked.
- Background: Android foreground service, Windows tray, Linux worker threads, iOS suspended, macOS none dedicated.
- Cancel stops workers, keeps stored data.

## Layer 3: offline store

Same on-disk format everywhere.

- Index: TSV, one line per URL:

  ```
  url \t file \t mime \t time \t size \t keepClass [\t encoding]
  ```

  `encoding` optional (old six-column indexes load); all parsers ignore trailing `\r` (CRLF). `size` = uncompressed bytes. Linux also bounds decompression with it; Linux/Apple count the limit against it, Android/Windows against payload file length.
- Payloads: named by SHA-1 of stored bytes (cross-URL dedupe); deleted only when unreferenced.
- Encoding: `0` raw, `1` legacy compressed, `2` zstd + eLMS dictionary. Code 1 = gzip (RFC 1952), zlib (RFC 1950) or raw deflate (RFC 1951) by writer: Apple writes raw deflate (code comments say zlib); Linux gzip when no dictionary; Android/Windows write only 0 or 2. Linux/Android/Windows read all three; Apple reads raw deflate and gzip, not zlib-wrapped. Compress text types (HTML, CSS, JS, JSON, XML, SVG) only if smaller; images, video, audio, PDF, ZIP stored raw. Apple's Compression framework has no dictionary API: writes 1, cannot read 2.
- Dictionary: `assets/elms-dict.zstd`, trained on eLMS text (lookup path: platform guides). Benchmark (400 real pages, 100 held out): zstd+dict 90.4% smaller than gzip; final 256 KB fastcover dict 94.3% smaller.
- Limit: default 500 MB, range 100 MB - 8 GB. Eviction only when space is needed (no timers): entries older than 30 days (TTL) first; then by keep class (finished courses, other pages, files, calendar, to-do, notifications, messages, enrolled courses), oldest first within class. Account switch demotes all entries to keep class `-1` (previous account evicted first).
- Concurrency (crawl workers + UI): Linux one GLib mutex; Apple one `NSLock`; Android `synchronized` + `ConcurrentHashMap` index; Windows `_lock` (index, never held during file I/O) + `_ioLock` (payload/index writes), order `_ioLock` then `_lock`.

## Update check

Every port asks `api.github.com/repos/Bobcatnesti/STI-eLMS/releases/latest` (no eLMS data or cookies sent), compares with its built version, notifies once per tag, never installs. Schedule: Android launch + daily job + menu item; iOS launch/timer + background refresh; macOS launch, activation, 12 h; Windows/Linux launch + 12 h.

## Settings

Same keys everywhere (`settings.conf`, SharedPreferences, UserDefaults):

| Key | Meaning |
| --- | --- |
| `cache_first` | Prefer cache over network |
| `block_images` | Data saver: block images |
| `wifi_only` | Pause crawls on non-allowed transports (Android manual starts exempt) |
| `auto_crawl` | Auto-cache on dashboard |
| `cache_limit_mb` | Store limit, 100-8000 |
| `debug_log` | Debug logging |
| `cache_enrolled`, `cache_finished`, `cache_messages`, `cache_notifications`, `cache_todo`, `cache_calendar`, `cache_files`, `cache_other_pages`, `cache_images`, `cache_styles`, `cache_scripts`, `cache_docs`, `cache_pdf`, `cache_video`, `cache_audio`, `cache_large_files` | Crawl category toggles; all on except finished courses (and video on some platforms) |

Menu: Android floating button, Windows system menu, Linux toolbar menu, iOS/macOS floating menu.

## Data locations

| Platform | Web profile | Offline store | Settings |
| --- | --- | --- | --- |
| Android | WebView app storage | `filesDir/offline-cache` | SharedPreferences |
| Windows | `%LOCALAPPDATA%\STI eLMS Cache\WebView2` | `%LOCALAPPDATA%\STI eLMS Cache\offline-cache` | `%LOCALAPPDATA%\STI eLMS Cache\settings.conf` |
| Linux | `~/.local/share/STIeLMSCache` + `~/.cache/STIeLMSCache` | `~/.local/share/STIeLMSCache/offline-cache` | `~/.local/share/STIeLMSCache/settings.conf` |
| iOS/macOS | default WKWebsiteDataStore | `Application Support/STIeLMSCache/offline-cache` | UserDefaults |

Linux honors XDG vars (+ `~/.config/STIeLMSCache` for the update marker). Mobile uninstall / clear data removes everything; desktop uninstall (MSI, `.deb`, deleting the app) leaves user data. Only non-browsing request added by the apps: the update check.

## Data flow

- Browse, interceptable (Android WebView, WebView2): if stored and (cache-first or offline) serve store; else fetch, store, show.
- Browse, not interceptable (WebKitGTK, WKWebView): WebKit HTTP cache; cache-first switches cache policy; data saver blocks images.
- Crawl: start -> snapshot cookies -> seed queue from current page -> worker pops top priority, fetches with session -> store payload + index (hash dedupe) -> extract links, filter http(s)/same-site/unseen, enqueue. Stops: user, caps, login redirect.
- Offline fallback (nav fails + network down, or cache-first): stored -> serve (interception) or write offline HTML and load; else "You're offline..." panel + Retry. Linux/Apple fallback is one HTML file, relative CSS/JS/images not rewritten (may render unstyled): platform API limit, not a bug.

## Platform mapping

| Concern | Android | Windows | Linux | iOS/macOS |
| --- | --- | --- | --- | --- |
| Engine | Android WebView | WebView2 | WebKitGTK 4.1 | WKWebView |
| Interception | Yes | Yes | No | No |
| Store | `OfflineStore.java` | `OfflineStore.cs` | `offline_store.c` | `OfflineStore.swift` |
| Crawler | `SiteCrawler.java` | `SiteCrawler.cs` | `site_crawler.c` | `SiteCrawler.swift` |
| Background | `CrawlService.java` | tray | threads | none |
| Settings | `MainActivity` prefs | `AppSettings.cs` | `settings.c` | `Settings.swift` |
| Compression | zstd+dict | zstd+dict | zstd+dict | raw deflate |
| Tests | `tools/storecheck` | `tests/StoreCheck` | `tests/*.c`, `make check` | none |

## Trade-offs

- Native over cross-platform framework: small installers, platform WebView, app-store expectations; cost: five copies of logic.
- App-owned store over HTTP cache: HTTP cache is opaque (no categories, size accounting, retention control).
- SHA-1 content addressing: free dedupe, refcounted deletion.
- Keep classes over strict LRU: needed course material outlives finished-course pages regardless of age.
- TTL only reorders eviction; nothing disappears until space is needed.
- Linux/Apple cannot intercept HTTPS: offline serving documented as best-effort, not faked.
- Security: same-site crawl, cookies scoped to `*.sti.edu` across redirects, no automatic in-app opening of external links.

Terms: eLMS = STI's NeoLMS at `elms.sti.edu`; Entra ID = Microsoft SSO; keep class = eviction priority.
