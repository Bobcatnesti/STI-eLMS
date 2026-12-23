# Windows wrapper - code and maintenance guide

This is the developer-facing guide to the Windows wrapper: how the code is organized, how data moves
through it, and what to watch out for when changing it. Build, publish and installer commands are
documented in [PLATFORM_GUIDE.md](PLATFORM_GUIDE.md) and are not repeated here. Installer internals live in
`packaging/windows/` and are summarized in section 9.

## 1. What this platform is

The Windows wrapper is a .NET 8 WinForms application (`STIeLMS.exe`) that hosts Microsoft Edge
WebView2 and wraps <https://elms.sti.edu/> - STI's NeoLMS behind Microsoft Entra ID SSO. On top of
the browser it provides what the site itself does not:

- A persistent Chromium profile, so the SSO session, cookies and the HTTP cache survive restarts.
- Web-resource interception for cache-first mode, data saver and offline serving from the app's own
  offline store.
- A background crawler (`SiteCrawler`) that walks the site with the logged-in session and fills an
  `OfflineStore` (TSV index + content-addressed payloads).
- A 30-day TTL, keep-class priority and a configurable size limit for the offline store.
- A per-machine MSI plus a setup exe that embeds it.

There is no toolbar. Every control lives in the window's system menu (`Alt+Space`) and is mirrored
in a tray menu while the app is hidden.

## 2. Stack and project layout

`windows/STIeLMSCache.Win/STIeLMSCache.Win.csproj` targets `net8.0-windows` with WinForms, nullable
reference types and implicit usings. The assembly is named `STIeLMS` while the root namespace is
`STIeLMSCache`. The project file also pins:

- `ApplicationHighDpiMode` `PerMonitorV2`, `InvariantGlobalization` and `SatelliteResourceLanguages=en`.
- `RestorePackagesWithLockFile` with a committed `packages.lock.json`, and
  `RuntimeIdentifiers=win-x64;win-arm64;win-x86` so restore records one stable graph per shipped
  architecture.
- `PublishSingleFile=true`, `IncludeNativeLibrariesForSelfExtract=true` and explicitly
  `SelfContained=false` - the shipped artifact is one framework-dependent exe.
- `<Version>1.0.0</Version>` for the assembly; the MSI product version is passed separately by the
  build script (see section 11).
- Package references `Microsoft.Web.WebView2` 1.0.2903.40 and `ZstdSharp.Port` 0.9.1.
- An embedded resource `elms-dict.zstd` from `assets/elms-dict.zstd`, used as the shared zstd dictionary.
- `Compile Remove="tests\**\*.cs"` so the check project is never compiled into the app.
- A `DropUnusedWebView2WpfReference` target that removes `Microsoft.Web.WebView2.Wpf` before reference
  resolution (the WebView2 package references its WPF control even in WinForms-only apps, which drags
  in WPF's `WindowsBase` and a dead assembly).

| Path | Role |
| --- | --- |
| `windows/STIeLMSCache.Win/Program.cs` | Entry point, single-instance guard, fatal error reporting |
| `windows/STIeLMSCache.Win/MainForm.cs` | Window, WebView2 host, system/tray menus, interception, theme, dialogs, crawl orchestration |
| `windows/STIeLMSCache.Win/SiteCrawler.cs` | Crawl queue, workers, fetch, link extraction, categories, keep classes |
| `windows/STIeLMSCache.Win/OfflineStore.cs` | TSV index + payload files, compression, dedupe, eviction, compaction |
| `windows/STIeLMSCache.Win/AppSettings.cs` | `settings.conf` key/value store and typed properties |
| `windows/STIeLMSCache.Win/DebugLog.cs` | 300-line in-memory ring buffer; disabling clears it |
| `windows/STIeLMSCache.Win/app.manifest`, `app.ico` | Windows 10/11 support declaration, app icon |
| `windows/STIeLMSCache.Win/tests/StoreCheck/` | Standalone console checks for `OfflineStore` |
| `packaging/windows/STIeLMS.wxs` | WiX v4/v5 MSI authoring |
| `packaging/windows/Setup/` | Setup exe that extracts and runs the embedded MSI |
| `packaging/windows/build-msi.ps1` | Publishes the exe, builds the MSI and the setup exe |

Runtime data, all under the per-user `%LOCALAPPDATA%\STI eLMS Cache`:

| Path | Written by | Contents |
| --- | --- | --- |
| `settings.conf` | `AppSettings` | `key=value` preferences (same keys as Android) |
| `WebView2\` | WebView2 | Chromium profile: cookies, HTTP cache (capped at 100 MB), local storage |
| `offline-cache\index.tsv` | `OfflineStore` | One TSV line per cached URL |
| `offline-cache\<40 hex chars>` | `OfflineStore` | Content-addressed payload named by SHA-1 |

## 3. Entry point and lifecycle

`Program.Main` is `[STAThread]` and does four things:

1. `ApplicationConfiguration.Initialize()`.
2. Takes a named mutex `Local\STIeLMSCache.SingleInstance` with `WaitOne(0)`. `AbandonedMutexException`
   is treated as ownership (the previous instance crashed). A second instance shows "STI eLMS is
   already running." and exits. The mutex is per logon session (`Local\`), not per machine.
3. Wires crash handling: `Application.SetUnhandledExceptionMode(CatchException)`,
   `Application.ThreadException` -> `ReportFatal(terminating: false)`, `AppDomain.UnhandledException`
   -> `ReportFatal(terminating: true)`, and `TaskScheduler.UnobservedTaskException` -> log and
   `SetObserved()`.
4. `Application.Run(new MainForm())`.

`MainForm`'s lifecycle:

- The constructor calls `AppSettings.Init()` before anything reads settings, sets the title,
  `MinimumSize` 420x640, `Size` 900x800, centers the window, enables double buffering, loads the icon
  from the executable, adds the WebView2 (fill) and the offline panel (fill, hidden), and calls
  `BuildOfflinePanel()`.
- `OnHandleCreated` appends the custom popup to the system menu once per window handle.
- `OnLoad` sets `DebugLog.Enabled` from settings, starts a worker that warms up the offline index
  (`OfflineStore.Instance.Count`), then awaits `StartWebViewAsync()`.
- `StartWebViewAsync` loops around `InitializeWebViewAsync`; on failure it shows
  `ShowWebViewStartupError` and repeats only when the user picks **Retry**.
- `InitializeWebViewAsync` is guarded by `_webViewInitializing`, creates (or reuses) the WebView2
  environment with the persistent user-data folder, applies WebView settings, wires events exactly
  once, injects the theme watcher script, starts the 2-second theme timer and navigates to
  `https://elms.sti.edu/`.
- `OnResize` suspends the WebView (`TrySuspendAsync`) while minimized and resumes it when restored;
  the theme timer only runs while the window is visible and not minimized
  (`OnVisibleChanged`/`UpdateThemeTimer`).
- `OnFormClosing`: a user-initiated close while a crawl is running is cancelled - the window is hidden
  and a tray icon appears instead; otherwise the app exits. When a crawl finishes while hidden, the
  handler sets `_exitRequested` and closes the form, so nothing keeps the app alive.
- `OnFormClosed` stops and disposes the theme timer, stops the crawler, disposes the tray icon/menu,
  destroys the system-menu popups and disposes the WebView.

## 4. Component map

| Type | Key members | Responsibility |
| --- | --- | --- |
| `Program` | `Main`, `ReportFatal` | Single instance, exception hooks, message loop |
| `MainForm` | `InitializeWebViewAsync`, `OnWebResourceRequested`, `StartCrawl`, `HandleSystemMenuCommand`, `SyncSystemMenuChecks` | Everything UI: hosting, interception, menus, tray, dialogs, crawl start/stop |
| `SiteCrawler` | `Config`, `Start`, `Stop`, `WorkerAsync`, `FetchAsync`, `Enqueue`, `Extract`, `KeepClassOf` | Breadth-first crawl with priority and politeness |
| `SiteCrawler.Config` | 16 booleans, `FromSettings`, `DefaultFor` | Per-type cache switches read from `AppSettings` |
| `OfflineStore` | `Instance`, `Put`, `Open`, `Read`, `Has`, `MimeOf`, `ApplyLimit`, `RemoveMatching`, `DemoteAll`, `Clear`, `VisitEntries` | Durable cache with dedupe, compression and eviction |
| `OfflineEntry` | `File`, `Mime`, `Time`, `Size`, `StoredSize`, `KeepClass`, `Encoding` | One index row (`Size` plain, `StoredSize` on disk) |
| `AppSettings` | `Init`, `GetBool`/`SetBool`, `GetInt`, `GetString`, `CacheFirst`, `DataSaver`, `WifiOnly`, `AutoCrawl`, `DebugEnabled`, `CacheLimitMb` | Preferences in `settings.conf` |
| `DebugLog` | `D`, `W`, `E`, `Dump`, `Enabled` | 300-line ring buffer, no-op while disabled; `Enabled = false` clears it under the lock |

## 5. Data flow

### 5.1 Startup and login

The WebView opens the eLMS home URL inside the persistent profile. The Entra ID redirect chain stays
in the app because `IsInternal` accepts `sti.edu`, `neolms.com`, `microsoftonline.com`,
`microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`, `msauth.net`, `msftauth.net` and
`windows.net` (and their subdomains). Anything else is cancelled in `OnNavigationStarting` and opened
in the default browser. The user logs in once; the WebView2 profile keeps the session across restarts.

A crawl is only allowed with a session:

- `StartCrawl` runs `document.querySelector('a[href="/log_in/form"]') ? 'loggedout' : 'loggedin'`
  and refuses with "Log in to eLMS first" when logged out.
- `RefreshCookiesAsync` snapshots cookies for the home URL into one `name=value; ...` header. The
  crawler receives a `cookieProvider` that only returns it for https URLs on `sti.edu` or `*.sti.edu`
  (`IsStiCookieHost`).
- `HandleNavigationCompletedAsync` stops the crawl when the URL contains `/log_in` or
  `login.microsoftonline`, or when the home page shows the login link. `StopCrawlForLogout` also clears
  `_autoCrawlStarted` so a later login can auto-crawl again.
- On `user_dashboard`, a script extracts `/user/(show|information|enrolled|completed)/(\d+)` from the
  document. When the id differs from a previously stored `last_user_id`, the app runs
  `OfflineStore.Instance.DemoteAll(-1)` (old entries drop to the lowest keep class) and clears the
  WebView disk cache. The new id is written only on a real change - every dashboard visit would
  otherwise rewrite `settings.conf`.
- Auto-crawl starts once per session when `user_dashboard` loads and `AutoCrawl` is on
  (`_autoCrawlStarted`).

### 5.2 Browsing

`WireWebViewEvents` adds a WebView2 resource filter for `*` / all contexts, so every request passes
through `OnWebResourceRequested` on the UI thread:

- Only `GET` requests are handled.
- Data saver (`block_images`) answers image requests with a `204 No Content` response when the URL is
  not already in the offline store.
- In cache-first mode, or when `SiteCrawler.HasInternet()` is false, `OfflineStore.Open(url)` is tried.
  A hit becomes a `200 OK` response with `Content-Type: <stored mime>`; a miss falls through to the
  network.

`OnNavigationCompleted` shows the offline panel (message plus **Retry**) for any unsuccessful
navigation except `OperationCanceled`; Retry hides it and reloads. External links from
`OnNewWindowRequested`/`OnNavigationStarting` are sent to `OpenExternal`, which only allows `http`,
`https` and `mailto`. If the shell cannot open one, `ShowExternalLinkFailed` offers **Copy link** and,
for web links, **Open inside the app** (a one-shot allowance consumed by `ConsumeOpenInside` - never
automatic).

The window chrome follows the page theme: the injected `ThemeWatcherScript` observes DOM mutations,
debounces 150 ms and posts `{stielmsTheme}`, while a 2-second timer re-probes anyway. The probe reads
the body background luminance, toggles the DWM dark title bar (attribute 20, falling back to 19) and
injects dark scrollbar CSS.

Crashes are handled in `OnProcessFailed`: renderer exits reload, an unresponsive renderer or exited
browser process gets a message box, everything else is only logged.

### 5.3 Crawling

`StartCrawl` requires the WebView, internet access and a session, snapshots the cookies, and seeds the
crawler with the current page URL (or the home URL). The crawler reports
`Progress(cached, queued, paused, note)` and `Finished(reason, cached)` back to the form:

- Progress becomes the window title (`Caching: 12 cached, 40 queued`, or a pause note). `Finished`
  resets the title and shows a summary box, unless a newer crawl has replaced it or the window is
  hidden - hidden means the app exits when the crawl ends.

`SiteCrawler.RunAsync` enqueues the seed and starts 1 worker on machines with 2 or fewer logical
processors, otherwise 2. Each worker loop:

1. Takes the best queued item (`SortedSet` ordered by category priority then FIFO sequence).
2. Stops the crawl with "Page limit reached" after 20,000 stored pages.
3. If the URL is already stored, `WalkCached` parses it for more links instead of fetching.
4. Pauses (requeue + 500 ms) when `WifiOnly` is on and no Wi-Fi/Ethernet adapter is up, or
   (requeue + 5 s) when there is no internet.
5. Fetches, and on 429/503 requeues and backs off 30 seconds.
6. Stores successful responses with `OfflineStore.Put`, extracts links from markup and CSS, then
   sleeps 750 ms.

`FetchAsync` uses one static `HttpClient` with automatic decompression, redirects disabled and
cookies disabled. Redirects are followed by hand (max 10) because the automatic follower would resend
the `Cookie` header to another host; the cookie provider is re-evaluated for every hop. A redirect to a
login host or `/log_in` sets the stop reason "Session expired - log in again". Non-200 responses are
dropped without retry. MIME comes from the response header or a small extension guess, then
`ShouldCache` decides by type and setting. The body is capped at the 10 MB large-file threshold when
large files are off, otherwise at the store limit, and the advertised `Content-Length` is checked
before reading.

`Enqueue` only accepts `http(s)` URLs on `elms.sti.edu` or `*.sti.edu`, skips
logout/delete/auth/language/account paths, strips fragments, and deduplicates by a 64-bit FNV-1a hash
of the URL after `Canonicalize` removes the `section_id` and `excalibur-click` query parameters. At
most 100,000 distinct URLs are remembered.

Page categories double as queue priorities and keep classes:

| Category | Priority | Keep class |
| --- | --- | --- |
| `CatEnrolled` (courses, dashboard, student pages) | 0 | 7 |
| `CatMessages` | 1 | 6 |
| `CatNotifications` | 2 | 5 |
| `CatTodo` | 3 | 4 |
| `CatCalendar` | 4 | 3 |
| `CatFiles` | 5 | 2 |
| `CatFinished` | 6 | 0 |
| `CatOther` | 7 | 1 |

Completed courses are learned from pages whose path contains `/user/completed/`: ids matching 5+
digits in course/class/lesson links are collected, and any later URL containing one of those ids is
classified as finished.

### 5.4 Serving from cache / offline fallback

`OfflineStore.Open` returns a stream plus MIME. Raw payloads are a seekable `FileStream`; compressed
payloads are inflated into a `MemoryStream` first because WebView2 needs an `IStream` it can query and
seek. `Open` and `Read` share one decode path (`Decode`: code 1 sniffs the legacy wrapper, code 2 is
zstd), so serving and crawling can never drift. Serving does not check the entry's age - the 30-day
TTL only affects eviction. The cached
response is always `200 OK`, and it is only attempted in cache-first mode or while offline; a miss
goes to the network. If a navigation fails anyway, the offline panel is shown over the page with a
Retry button.

## 6. Offline store

`OfflineStore` is a process-wide `Lazy` singleton rooted at `%LOCALAPPDATA%\STI eLMS Cache\offline-cache`;
the internal constructor taking a directory is the test seam.

Index format, one line per URL (same shape as Android):

```text
url \t file \t mime \t time \t size \t keepClass \t encoding
```

`file` is the payload name, `time` is Unix milliseconds, `size` is the plain (uncompressed) byte
count, and `encoding` is `0` raw, `1` legacy compressed (gzip, zlib or raw deflate) or `2` zstd with
the shared dictionary. Older lines with five or six columns parse with a missing keep class as 0 and a
missing encoding as raw; unknown encoding codes also mean raw. The in-memory total used for the limit
and for `Bytes` tracks the payload file length instead (the index has no stored-size column). Index
lines are written and parsed with invariant culture, so the shared format never follows the machine's
locale. Payload file names are the lowercase hex SHA-1 of the stored bytes, so identical payloads
share one file.

Textual MIME types (`text/`, html, xml, json, javascript, css, svg) are compressed with zstd level 3
and the embedded `elms-dict.zstd` dictionary, but only when the result is smaller; images, video,
audio, PDF and other binaries stay raw. Compressor/decompressor contexts are `[ThreadStatic]` because
the dictionary load dominates each call and zstd contexts are not thread-safe. Code-1 entries are
still read: the reader sniffs the header for gzip, zlib or raw deflate.

Limits and policy:

- `LimitBytes` = `max(1, CacheLimitMb) * 1 MB` (default 500 MB). `Put` snapshots it once, so the put
  and the eviction it triggers use the same value even if the user changes the setting in between.
- Entries older than 30 days are evicted first, then lowest keep class, then oldest. Nothing is
  deleted on a timer; eviction runs only when the store exceeds the limit or `ApplyLimit` is called.
- `Put` rejects payloads larger than the limit. Reads cap inflation at `max(64 MB, LimitBytes)` so a
  corrupt or hostile file cannot cause an OOM, and inflate through a rented `ArrayPool<byte>` buffer
  instead of allocating one per read.

Loading (`EnsureLoaded`) parses the index under the I/O lock, tolerates CRLF line endings, validates
each file name as exactly 40 lowercase hex characters (which also keeps paths inside the cache
directory), skips malformed lines, sweeps payload files that no index entry references, and drops
entries whose payload is missing. A failed read is retried by the next store call.

Writes (`Put`) compress and hash outside the locks, then hold the I/O lock: write the payload
atomically (thread-id-suffixed temp file, skipping the write when the hash already exists), update the
in-memory index, evict if needed, append one index line, delete unreferenced payloads, and compact the
index when stale lines exceed `max(64, live / 4)`. If the new entry is itself the eviction victim,
`Put` returns false and writes no index line. Eviction picks victims with a linear scan (switching to
a full sort after 32 victims), so a full store does not sort the whole index on every put.

Locking: `_lock` guards the in-memory index and is never held during file I/O; `_ioLock` serializes
payload writes and index-file writes. Order is always `_ioLock` then `_lock` (same in `Put`,
`RemoveMatching` and `Clear`). Reads take only `_lock` and open files with
`FileShare.Read | FileShare.Delete`, so eviction can delete a file while it is being served.

Callers: `Has`/`Open` from WebView interception, `Read`/`MimeOf` from the crawler, `Put` from the
crawler, `VisitEntries` from per-category sizes, `RemoveMatching` from pruning a type, `DemoteAll` from
account switches, `ApplyLimit` from the cache-limit dialog, and `Clear` from the menu.

`tests/StoreCheck` exercises the real `OfflineStore.cs` against a temp directory: zstd round trip and
reload, legacy code-1 payloads (gzip, zlib and raw deflate), CRLF index lines, payload-length byte
totals, dedupe, raw binaries, the old 6-column index, eviction with shared files,
self-eviction, deferred compaction, missing or corrupt payloads, `RemoveMatching`, `DemoteAll` (the
index is rewritten with the new keep class), `ApplyLimit` evicting the lowest keep classes first
(through the sort path on a large overflow), TTL-first eviction, `Clear` wiping entries, payloads and
the index, and concurrent writers plus a reader.
It also checks the real `AppSettings` defaults (Auto-crawl off on a fresh install) and the real
`DebugLog` (6 assertions: enabling collects lines, enabling again keeps them, disabling clears the
log, disabled writes are dropped, re-enabling does not bring old lines back, and the re-enabled log
collects again).

## 7. Settings and menu surface

Settings are stored as `key=value` lines in `%LOCALAPPDATA%\STI eLMS Cache\settings.conf`, the same
keys as the Android app; integer values are written and parsed with invariant culture. `Save` writes a
temp file and swaps it in (`File.Replace` or `File.Move`), so a
crash cannot truncate the file; failures are logged and the value stays in memory for the session.
When `Init` failed (no profile directory), values stay in memory and nothing is written to disk.

| Key | Property | Default | Consumer |
| --- | --- | --- | --- |
| `cache_first` | `CacheFirst` | `false` | Interception |
| `block_images` | `DataSaver` | `false` | Interception |
| `wifi_only` | `WifiOnly` | `true` | Crawler |
| `auto_crawl` | `AutoCrawl` | `false` | Auto start + menu |
| `debug_log` | `DebugEnabled` | `false` | `DebugLog` |
| `cache_limit_mb` | `CacheLimitMb` | `500` | `OfflineStore` |
| `last_user_id` | - (string) | `""` | Account-switch detection |
| `cache_*` (16 keys) | `SiteCrawler.Config` | all `true` except `cache_finished` | `ShouldCache` |

The 16 `cache_*` keys are `cache_enrolled`, `cache_finished`, `cache_messages`, `cache_notifications`,
`cache_todo`, `cache_calendar`, `cache_files`, `cache_other_pages`, `cache_images`, `cache_styles`,
`cache_scripts`, `cache_docs`, `cache_pdf`, `cache_video`, `cache_audio` and `cache_large_files`.

The system menu is the primary UI. Commands use ids starting at `0x3000` in steps of `0x10` (the low 4
bits are reserved by Windows), with the 16 cache items at `0x3100 + i * 0x10`. `WM_SYSCOMMAND` is
masked with `0xFFF0`; `WM_INITMENU`/`WM_INITMENUPOPUP` refresh check marks; `WM_NCDESTROY` detaches and
destroys the popups. The menu contains Refresh, Cache site, Stop caching, Cache-first mode, Data saver,
Auto-crawl, Wi-Fi Cache only, a "What to cache" submenu (each item appends its cached size when
non-zero), Cache limit..., Clear cache, Debug logging and Debug log. Turning Debug logging off
clears the ring buffer.

The tray menu reuses the same command ids through `_trayCommands`, so every toggle is implemented once
in `HandleSystemMenuCommand`. It appears only when the window is closed to the tray during a crawl;
"Exit" sets `_exitRequested` and closes the form.

Dialogs are hand-built WinForms:

- **Cache limit** is a `TrackBar` from 1 to 80, 100 MB per step (100 MB to 8 GB); OK saves the value
  and runs `ApplyLimit` on a worker.
- **Debug log** shows the ring buffer plus a state/settings dump, with Copy and Save.
- Unchecking a type offers to delete what it already stored, after a Delete/Keep confirmation that
  shows the size.

## 8. Concurrency, limits and performance

Threads and synchronization:

- UI thread: WebView events, menus, dialogs, interception lookups.
- Crawler workers: 1-2 thread-pool tasks, coordinated by `_queueLock` (`Monitor.Wait`/`PulseAll`) and
  cancelled through `_cts`.
- `OfflineStore`: `_lock` for the index, `_ioLock` for disk writes; lock order `_ioLock` -> `_lock`.
- `AppSettings.Lock`, `DebugLog.Lock` and `_completedIds` protect their own small state.

| Limit | Value | Where |
| --- | --- | --- |
| Crawl workers | 1 if `ProcessorCount <= 2`, else 2 | `SiteCrawler` |
| Delay between requests | 750 ms | `SiteCrawler.DelayMs` |
| Max stored pages per crawl | 20,000 | `MaxPages` |
| Max distinct URLs | 100,000 | `MaxSeen` |
| Large-file threshold | 10 MB | `LargeFileBytes` |
| Redirects per fetch | 10 | `MaxRedirects` |
| Rate-limit backoff | 30 s | `WorkerAsync` |
| Pause poll | 500 ms (Wi-Fi), 5 s (no internet) | `WorkerAsync` |
| Network probes memoized | 1 s (internet), 2 s (Wi-Fi/Ethernet) | `SiteCrawler` |
| Theme probe | 2 s timer, 150 ms watcher debounce | `MainForm` |
| WebView disk cache | 100 MB | `InitializeWebViewAsync` |
| Offline store default | 500 MB (dialog: 100 MB-8 GB) | `AppSettings` |
| Payload TTL | 30 days | `OfflineStore.TtlMs` |
| Inflation cap | `max(64 MB, limit)` | `OfflineStore` |
| Debug log | 300 lines | `DebugLog` |
| zstd level | 3 | `OfflineStore` |

Performance-relevant choices in the code: the index is parsed once on a startup worker; the crawl queue
is a `SortedSet` (`O(log n)` per item); reads never hold the index lock during file I/O; payloads are
deduplicated by hash; response bodies and store reads use rented 80 KB `ArrayPool<byte>` buffers
instead of one allocation per page; index compaction is amortized (the comment records 6.2 ms/put at
the limit vs 1.9 ms below it at 2k entries); per-category sizes are computed only when the "What to
cache" submenu itself opens. The remaining
UI-thread cost is `OnWebResourceRequested`, whose store lookups run on the UI thread (marked
`TODO(F31)`: use a deferral to move them to a worker).

## 9. Build, test and CI

Build and MSI commands are in [PLATFORM_GUIDE.md](PLATFORM_GUIDE.md). Developer notes beyond that file:

- The store check runs from `windows/STIeLMSCache.Win/tests/StoreCheck` with `dotnet run -c Release`.
  It links the app's real `OfflineStore.cs`, `AppSettings.cs` and `DebugLog.cs` (so the settings
  defaults are exercised for real, not through a stub) and writes to a GUID directory under
  `%TEMP%\opencode\storecheck`, so it never touches the user's cache.
- `build-msi.ps1` validates the version (`major.minor.build`, first two fields <= 255, build <=
  65535), stops a running `STIeLMS.exe`, publishes to `out/win-single`, builds the MSI with WiX,
  asserts the MSI's real `ProductVersion` matches `-Version`, copies it to
  `out/setup-payload/STIeLMS.msi` and publishes `out/STIeLMS-setup.exe` with that version. It prefers
  `%USERPROFILE%\.dotnet\dotnet.exe` over `dotnet` on PATH.
- The MSI is per-machine (`Program Files\STI eLMS`, Start-menu shortcut, Apps & features icon), keeps a
  stable `UpgradeCode` and lets WiX generate a per-version `ProductCode`. It blocks downgrades and
  checks for the .NET 8 Desktop Runtime via a directory search plus HKLM/HKCU registry searches;
  WebView2 is only mentioned in the failure message.
- The setup exe extracts the embedded MSI to a random temp file, runs `msiexec /i <msi>` forwarding its
  own arguments (for example `/quiet`) and gives up after 30 minutes.
- CI (`.github/workflows/build-release.yml`, `windows` job) is a matrix: x64 and x86 on
  `windows-latest`, ARM64 on `windows-11-arm`. Each leg installs .NET 8 and WiX 5.0.2, runs
  `StoreCheck` (x64/ARM64), runs `build-msi.ps1 -Version 0.1.<run_number> -Arch <arch>`
  (which publishes `win-<arch>` to `out/win-single` once), installs and uninstalls its MSI
  (x64/ARM64), and uploads `out/win-single` as the app ZIP plus the MSI/setup exe. The
  release job repackages them as per-arch zips and installers.

## 10. Common maintenance tasks

1. **Add or rename a cache category.** Touch all of: `MainForm.CacheItems` (label + key),
   `SiteCrawler.Config` (field, `FromSettings`), `SiteCrawler.ShouldCache` (which MIME types it
   gates), and `MainForm.CacheKeyFor` (per-type sizes and pruning). If it is a page category, also
   update `CategoryOf` and `KeepClassOf`. Keep the settings key identical to Android's.
2. **Change crawl limits.** The constants sit at the top of `SiteCrawler` (`DelayMs`, `MaxPages`,
   `MaxSeen`, `LargeFileBytes`, `MaxRedirects`); worker count derives from `ProcessorCount`.
3. **Change the store format.** Edit `OfflineStore.IndexLine`/`EnsureLoaded`, keep new columns
   optional at the end so old parsers still work, update `StoreCheck` with a legacy-format test, and
   coordinate with Android - the index format is shared.
4. **Swap the zstd dictionary.** Replace `assets/elms-dict.zstd`; both the app and the check project
   embed it by path. Existing payloads were compressed with the old dictionary and are not
   re-encoded, so clear the offline cache when swapping it.
5. **Update a package.** Change the `PackageReference`, restore, and commit the regenerated
   `packages.lock.json` (the project restores locked).
6. **Add a menu command.** Pick a 16-aligned id, append it in `OnHandleCreated`, handle it in
   `HandleSystemMenuCommand`, add check sync in `SyncSystemMenuChecks`, and add it to the tray via
   `AddTrayCommand` plus `SyncTrayMenuChecks`.
7. **Debug the WebView.** Set `STIELMS_DEBUG_PORT` before launch to add `--remote-debugging-port`;
   DevTools are enabled only in Debug builds. Enable debug logging from the menu to fill the
   300-line log.
8. **Cut a release.** `build-msi.ps1 -Version x.y.z [-Arch x64|x86|arm64]` for the installer; note
   that the app assembly version comes from the csproj, not from `-Version`.

## 11. Gotchas and known limitations

- `windows/PLATFORM_GUIDE.md` lists the cycle-2 audit items left open on purpose (W2-07, W2-08, W2-11, W2-14,
  W2-15, W2-20, W2-21). They are not repeated here.
- The system menu is owned by Windows: custom ids must stay 16-aligned, and the popups must be detached
  and destroyed (`RemoveSystemMenuPopups`) or the window leaks dangling menu handles.
- The single-instance mutex is `Local\`, so it only covers one logon session; two sessions of the same
  user could still share the same `%LOCALAPPDATA%` cache.
- Session cookies are only handed to https STI hosts. That is why redirects are followed manually -
  the automatic follower would resend the cookie to another host.
- Compressed payloads are inflated fully in memory on the UI thread while intercepting (WebView2 needs
  a seekable stream). This is the open `F31` item; very large cached text pages are the worst case.
- Stale index lines survive until compaction, and loading only drops a line when its payload file is
  missing. Because payload files are shared by content hash, an evicted URL whose payload is still
  referenced by another entry can reappear after a restart, and the reloaded store can be over the
  limit until the next `Put` or `ApplyLimit`.
- The cache-limit dialog works in 100 MB steps (100 MB to 8 GB) even though the store accepts any
  `cache_limit_mb` value; opening the dialog on a smaller hand-edited value clamps it to 100 MB.
- `MainForm.CacheKeyFor` has no `cache_finished` or `cache_large_files` case: finished-course pages are
  attributed by path like any other page (course pages land under "Enrolled course"), so unchecking
  "Finished course" never offers to prune anything, while unchecking "Enrolled course" can delete
  them. "Large files" is only a crawler cap toggle with no stored bytes of its own.
- The exe's version metadata stays `1.0.0` (csproj) while the MSI and setup exe carry the `-Version`
  value.
- Completed-course detection only works after a `/user/completed/` page has been fetched; with
  "Finished course" caching off, finished pages are treated as enrolled.
- Link extraction decodes markup as UTF-8 regardless of the page's declared charset; stored bytes are
  untouched, only parsing could miss links.
- Entry age is not checked when serving from cache - a 6-month-old page is still returned offline. The
  TTL only decides eviction order.
- The offline panel appears for any failed navigation (except a cancel), not only when the page is
  actually missing from the store.
- Data saver only blocks images, and only when they are not already cached; non-GET requests are never
  intercepted or crawled.
- On an account switch, old entries are demoted to keep class `-1` rather than deleted. They remain on
  disk and readable until eviction - a deliberate trade-off noted in the code.
- `StoreCheck` is a separate project outside the app build; run it manually after touching
  `OfflineStore` (CI runs it for x64 and ARM64).
