# Architecture and code design

This document explains the design shared by all five wrappers and where each
piece lives. The per-platform guides (`<platform>/DEVELOPMENT.md`) go file by
file; this one stays at the level that is common to all of them.

## One product, five implementations

There is no shared runtime: Android is Java, Windows is C#, Linux is C, and
iOS/macOS are Swift. Each platform re-implements the same three layers in its
native stack:

```
+---------------------------------------------------------------+
| Layer 1 - WebView shell (native)                              |
|   WebView + persistent profile + host policy + downloads      |
+---------------------------------------------------------------+
| Layer 2 - cache and crawl control                              |
|   settings + menu, crawler workers, priority queue             |
+---------------------------------------------------------------+
| Layer 3 - offline store                                       |
|   TSV index + content-addressed payloads, zstd/gzip, eviction  |
+---------------------------------------------------------------+
```

The duplication is deliberate: each app uses the platform's own WebView,
installer format and UI conventions, and stays small. The cost is that
behavior must be kept in sync by hand - see
[MAINTENANCE.md](MAINTENANCE.md#sync-the-shared-apple-sources).

The `ios/` and `macos/` shared files stay duplicated rather than symlinked or
moved into a shared framework: each XcodeGen project compiles its own folder,
and a symlink would make the Windows checkout unreliable. A structure audit
confirmed that no directory rename or merge would improve navigation, so the
repository keeps the flat per-platform layout.

## Layer 1: the WebView shell

Every app is a single WebView (plus menus) pointed at `https://elms.sti.edu/`.

- **Persistent profile.** Cookies, local storage and the HTTP cache survive
  restarts, so the Entra ID login is done once per device.
- **Host policy.** STI hosts (`elms.sti.edu`, `*.sti.edu`) and the Microsoft
  login hosts stay inside the app. Everything else opens in the system
  browser. Only `http`/`https` links (plus `mailto` on Windows, and
  `mailto`/`tel`/`sms` on the other platforms) are considered openable;
  anything else is ignored. When nothing can open a link, a dialog
  shows the URL with **Copy link** and, for web links, **Open inside the app** -
  never automatically.
- **Popups fold into the same view.** `target="_blank"` / `window.open()`
  navigations are loaded in the main WebView so the session stays in one
  cookie jar.
- **Downloads** go to the platform's normal handling (Android download
  manager, WebView2 default, a Downloads-folder save on Linux, `WKDownload` on
  Apple).
- **Offline fallback.** A failed navigation shows an offline panel with a
  Retry button; a canceled navigation is not treated as a failure.

## Layer 2: the crawler

The crawler is a background worker inside the app that walks the site with the
logged-in session and feeds the offline store.

- **Start.** Manual ("Cache site") or automatic on the dashboard after login
  (`auto_crawl`, default off; Android also checks charging/battery >= 15%).
  "Wi-Fi only" pauses the crawl on non-allowed transports; only Android lets
  a manual start ignore it (explicit user consent) - Windows, Linux and the
  Apple apps enforce it on manual starts too.
- **Frontier.** A priority queue ordered by content category - course
  content first, then messages, notifications, to-do, calendar, files,
  finished courses, rest - deduplicated by a canonical URL hash.
- **Fetch rules.** Same-site (`*.sti.edu`) only; Android and Linux crawl
  `https` only, while Windows and Apple also accept `http` links; session
  cookies attached only to `*.sti.edu` requests; a politeness delay (750 ms)
  between requests; 30 s back-off on HTTP 429/503 (Linux and Apple drop a URL
  after 3 rate-limit retries, Android and Windows requeue it without an
  attempt cap);
  logout/delete URLs skipped; `20000` pages / `100000` seen URLs caps
  (`4000`/`15000` with a longer delay on Android and Apple low-memory devices).
- **Session expiry.** A fetch that ends on a Microsoft login page or a
  `/log_in` URL stops the crawl. eLMS allows one active session per account,
  so logging in elsewhere kicks this app - the cache is kept and a later
  crawl resumes.
- **Incremental.** URLs already cached are not downloaded again, but their
  links are still walked.
- **Background.** Android uses a foreground service, Windows a tray icon;
  iOS/macOS are suspended in the background, Linux runs worker threads.
- **Cancellation.** Stop caching cancels workers and keeps what was stored.

## Layer 3: the offline store

One implementation per platform, same on-disk format:

- **Index.** A TSV file, one line per URL:

  ```
  url \t file \t mime \t time \t size \t keepClass [\t encoding]
  ```

  The trailing encoding column is optional, so old six-column indexes still
  load, and a trailing `\r` from a CRLF (Windows-written) index is ignored by
  every parser. `size` is the plain (uncompressed) byte count on every
  platform. Linux also uses it to bound decompression, and Linux and Apple
  account the store limit against it; Android and Windows keep their disk
  accounting on the actual payload file length instead.
- **Payloads.** Files are named by the SHA-1 of their stored bytes. Identical
  responses from different URLs are stored once; a file is deleted only when
  no index entry references it.
- **Encoding.** `0` raw, `1` legacy compressed, `2` zstd + the trained eLMS
  dictionary. Code 1 may hold gzip (RFC 1952), zlib-wrapped deflate (RFC
  1950) or raw deflate (RFC 1951), depending on the writer: Apple writes
  zlib, Linux writes gzip when no dictionary is available, and Android/Windows
  only write 0 or 2. The Linux, Android and Windows readers accept all three;
  the Apple reader decodes its own zlib payloads and gzip, but not raw
  deflate. Text-like payloads (HTML, CSS, JS, JSON, XML, SVG) are compressed
  when that actually shrinks them; already-compressed types (images, video,
  audio, PDF, ZIP) are stored as-is. Apple's Compression framework has no
  dictionary API, so the Apple apps write encoding 1 with its zlib codec and
  cannot read encoding 2.
- **Dictionary.** `assets/elms-dict.zstd`, trained on eLMS text. How each app
  finds it is described in its platform guide. Measured on 400 real eLMS
  pages, on a holdout of 100 unseen pages: zstd with the dictionary was 90.4%
  smaller than gzip; the final 256 KB fastcover dictionary reached 94.3%
  smaller than gzip.
- **Limit and eviction.** Default 500 MB, configurable 100 MB - 8 GB. When
  space is needed, entries are evicted by keep class (finished courses first,
  then other pages, files, calendar, to-do, notifications, messages, enrolled
  courses) and oldest-first within a class. Entries older than 30 days (TTL)
  are evicted before everything else - but nothing is ever deleted on a
  timer, only when something new needs the space. After an account switch all
  entries are *demoted* (keep class `-1`) instead of deleted, so the previous
  account's data goes first.
- **Concurrency.** The store is safe to use from crawl workers and the UI
  thread. Linux uses one GLib mutex and Apple one `NSLock`; Android uses a
  `synchronized` monitor with a `ConcurrentHashMap` index; Windows uses two
  locks - `_lock` for the in-memory index (never held during file I/O) and
  `_ioLock` for payload and index-file writes, always taken `_ioLock` then
  `_lock`.

## Settings

The same key set is used on every platform (`settings.conf`, SharedPreferences
or UserDefaults):

| Key | Meaning |
| --- | --- |
| `cache_first` | Prefer cached content over the network. |
| `block_images` | Data saver: block images while browsing. |
| `wifi_only` | Pause crawls on non-allowed transports; Android exempts manual starts. |
| `auto_crawl` | Start caching automatically on the dashboard. |
| `cache_limit_mb` | Offline store limit, 100 - 8000. |
| `debug_log` | Enable debug logging. |
| `cache_enrolled`, `cache_finished`, `cache_messages`, `cache_notifications`, `cache_todo`, `cache_calendar`, `cache_files`, `cache_other_pages`, `cache_images`, `cache_styles`, `cache_scripts`, `cache_docs`, `cache_pdf`, `cache_video`, `cache_audio`, `cache_large_files` | Per-category toggles for the crawler; everything is on by default except finished courses (and video on some platforms). |

The menu that edits them is platform-specific: a floating button on Android,
the window system menu on Windows, a toolbar menu on Linux, and a floating
menu on iOS and macOS.

## Where the data lives

| Platform | Web profile (cookies, HTTP cache) | Offline store | Settings |
| --- | --- | --- | --- |
| Android | WebView app storage | `filesDir/offline-cache` | SharedPreferences |
| Windows | `%LOCALAPPDATA%\STI eLMS Cache\WebView2` | `%LOCALAPPDATA%\STI eLMS Cache\offline-cache` | `%LOCALAPPDATA%\STI eLMS Cache\settings.conf` |
| Linux | `~/.local/share/STIeLMSCache` + `~/.cache/STIeLMSCache` | `~/.local/share/STIeLMSCache/offline-cache` | `~/.local/share/STIeLMSCache/settings.conf` |
| iOS / macOS | WKWebsiteDataStore default | `Application Support/STIeLMSCache/offline-cache` | UserDefaults |

XDG variables are honored on Linux. Uninstalling or clearing app data removes
all of it; nothing is sent anywhere else.

## Data flow

### Browsing

```
WebView navigation
  -> interception available? (Android WebView / WebView2)
       yes: offline store has it and cache-first/offline? serve stored copy
            else fetch network, store response, show it
       no (WebKitGTK / WKWebView): normal WebKit HTTP cache
            cache-first switches the cache policy, data saver blocks images
```

### Crawling

```
start (manual / auto) -> snapshot cookies -> queue seeds from current page
  -> worker: pop highest-priority URL -> fetch with session
       -> store payload + index entry (dedupe by content hash)
       -> extract links -> filter http(s)/same-site/seen -> enqueue
  -> stop: user, caps reached, or login redirect
```

### Offline fallback

```
navigation fails and network is down (or cache-first)
  -> entry exists in store?
       yes: serve it (interception) or write an offline HTML file and load it
       no : show "You're offline..." panel with Retry
```

On Linux and Apple the fallback page is a single HTML file: its relative CSS,
JS and images are not rewritten, so it may render unstyled. That is a platform
API limit, not a bug - see the platform guides.

## Per-platform mapping

| Concern | Android | Windows | Linux | iOS / macOS |
| --- | --- | --- | --- | --- |
| Language | Java | C# | C | Swift |
| Web engine | Android WebView | WebView2 | WebKitGTK 4.1 | WKWebView |
| Request interception | Yes | Yes | No | No |
| Store file | `OfflineStore.java` | `OfflineStore.cs` | `offline_store.c` | `OfflineStore.swift` |
| Crawler | `SiteCrawler.java` | `SiteCrawler.cs` | `site_crawler.c` | `SiteCrawler.swift` |
| Background crawl | `CrawlService.java` | tray icon | worker threads | none (foreground) |
| Settings | `MainActivity` prefs | `AppSettings.cs` | `settings.c` | `Settings.swift` |
| Compression | zstd + dict | zstd + dict | zstd + dict | zlib (no dict) |
| Tests | `tools/storecheck` | `tests/StoreCheck` | `tests/*.c`, `make check` | none checked in |

Details, class lists and quirks are in `android/DEVELOPMENT.md`,
`windows/DEVELOPMENT.md`, `linux/DEVELOPMENT.md`, `ios/DEVELOPMENT.md` and
`macos/DEVELOPMENT.md`.

## Design decisions and trade-offs

- **Native per platform instead of one cross-platform framework.** Keeps the
  installers small, uses the platform's own WebView, and matches each app
  store's expectations. The price is five copies of the same logic.
- **An app-owned offline store instead of relying on the HTTP cache.** The
  HTTP cache is opaque, has no categories, no size accounting and no control
  over what is kept. The store enables per-type toggles, sizes, limits and
  keep-class eviction.
- **Content addressing.** SHA-1 payload names give free dedupe across URLs and
  safe deletion by reference counting.
- **Keep classes instead of strict LRU.** Course material a student might
  need offline outlives pages of finished courses, regardless of age.
- **TTL reorders eviction only.** Nothing disappears behind the user's back;
  the cache shrinks when something new needs room.
- **Honest platform limits.** Linux and Apple cannot intercept HTTPS
  requests, so their offline serving is documented as best-effort instead of
  being faked. The documentation follows the same rule.
- **Security boundaries.** Same-site crawling (Android and Linux `https` only;
  Windows and Apple also follow `http` links), cookies scoped to `*.sti.edu`
  even across redirects, and no automatic in-app opening of external links.

## Vocabulary

- **eLMS** - the STI learning site at `elms.sti.edu` (NeoLMS).
- **wrapper** - an app that hosts one site in a native WebView.
- **WebView** - the platform's embedded browser engine (Android WebView,
  WebView2, WebKitGTK, WKWebView).
- **Entra ID** - Microsoft's identity service the site redirects to for login.
- **crawler** - the in-app worker that walks the site with the session and
  fills the offline store.
- **offline store** - the app-owned cache: a TSV index plus payload files.
- **keep class** - an entry's eviction priority (enrolled courses are kept
  longest, finished courses are dropped first).
- **TTL** - entries older than 30 days are evicted first; nothing is deleted
  on a timer.
- **cache-first** - prefer cached content over the network.
- **data saver** - block images while browsing.
- **dictionary** - `assets/elms-dict.zstd`, a zstd dictionary trained on eLMS
  text to compress pages better.
