[← Back to README](../README.md)

# Windows code guide

.NET 8 WinForms (`STIeLMS.exe`) + WebView2 on <https://elms.sti.edu/>: persistent Chromium profile, request interception (cache-first, data saver, offline), background crawler, TTL/keep-class/size-limited store, MSI + setup exe. No toolbar; system menu (`Alt+Space`), mirrored in tray. Build/usage: [PLATFORM_GUIDE.md](PLATFORM_GUIDE.md). Shared design/store format: [../ARCHITECTURE.md](../ARCHITECTURE.md).

## 1. Project

`STIeLMSCache.Win.csproj`: `net8.0-windows`, WinForms, nullable, implicit usings; assembly `STIeLMS`, namespace `STIeLMSCache`; `PerMonitorV2`, `InvariantGlobalization`, `SatelliteResourceLanguages=en`; `RestorePackagesWithLockFile` (committed `packages.lock.json`), `RuntimeIdentifiers=win-x64;win-arm64;win-x86`; `PublishSingleFile`, `IncludeNativeLibrariesForSelfExtract`, `SelfContained=false`; `<Version>0.0.0</Version>` (local; CI/`build-msi.ps1` override); `Microsoft.Web.WebView2` 1.0.2903.40, `ZstdSharp.Port` 0.9.1; embedded `assets/elms-dict.zstd`; `Compile Remove="tests\**\*.cs"`; target `DropUnusedWebView2WpfReference` removes `Microsoft.Web.WebView2.Wpf` (else drags in WPF `WindowsBase`).

| Path | Role |
| --- | --- |
| `Program.cs` | entry, single instance, fatal errors |
| `MainForm.cs` | window, WebView2, menus/tray, interception, theme, dialogs, crawl orchestration |
| `SiteCrawler.cs` | queue, workers, fetch, links, categories, keep classes; `Config` (16 bools, `FromSettings`, `DefaultFor`) |
| `OfflineStore.cs` | index, payloads, compression, dedupe, eviction, compaction; `OfflineEntry{File,Mime,Time,Size,StoredSize,KeepClass,Encoding}` |
| `AppSettings.cs` | `settings.conf` store (`Init`, `GetBool`/`SetBool`, `GetInt`, `GetString`) |
| `ReleaseUpdateChecker.cs` | GitHub release check; `MainForm.ShowUpdateNotification` |
| `DebugLog.cs` | 300-line ring buffer (`D`/`W`/`E`/`Dump`/`Enabled`); no-op when off; disabling clears under lock |
| `app.manifest`, `app.ico` | Win 10/11 support, icon |
| `tests/StoreCheck/` | console store checks |
| `../../packaging/windows/` | `STIeLMS.wxs` (WiX v4/v5), `Setup/`, `build-msi.ps1` |

Data (`%LOCALAPPDATA%\STI eLMS Cache`): `settings.conf`, `WebView2\` (profile; HTTP cache capped 100 MB), `offline-cache\index.tsv` + 40-hex SHA-1 payloads.

## 2. Lifecycle

`Program.Main` (`[STAThread]`): `ApplicationConfiguration.Initialize`; mutex `Local\STIeLMSCache.SingleInstance` `WaitOne(0)` (`AbandonedMutexException` = owned; second instance: "STI eLMS is already running."; per logon session); `CatchException`, `ThreadException` -> `ReportFatal(false)`, `AppDomain.UnhandledException` -> `ReportFatal(true)`, `UnobservedTaskException` -> log + `SetObserved`; `Run(new MainForm())`.

`MainForm`:

- Ctor: `AppSettings.Init()` first; min 420x640, size 900x800, centered, double buffer, exe icon, WebView2 + offline panel (`BuildOfflinePanel`).
- `OnHandleCreated`: append system-menu popup (once per handle). `OnLoad`: `DebugLog.Enabled`, warm `OfflineStore.Instance.Count` on worker, `await StartWebViewAsync()`.
- `StartWebViewAsync` retries `InitializeWebViewAsync` only on user **Retry** (`ShowWebViewStartupError`). Init (guarded `_webViewInitializing`): environment with user-data folder, settings, events once, theme watcher, 2 s theme timer, navigate home.
- `OnResize`: `TrySuspendAsync` when minimized; timer only while visible and not minimized (`OnVisibleChanged`/`UpdateThemeTimer`).
- `OnFormClosing`: user close during crawl -> cancel, hide, tray; crawl finishing hidden sets `_exitRequested`, closes. `OnFormClosed`: stop timer/crawler, dispose tray, menu popups, WebView.

Update check: `OnLoad` starts `ReleaseUpdateChecker` (immediately, then every 12 h while running): `GET api.github.com/repos/Bobcatnesti/STI-eLMS/releases/latest` (12 s timeout; failures silent), compares numbers in `tag_name` with the assembly version (dev `0.0.0` sees any release as newer). Once per tag (`last-update-notified.txt` in data dir): temporary tray icon + balloon (removed after 30 s); click opens release page. No install, no menu item.

## 3. Session and browsing

- `IsInternal` (+ subdomains): `sti.edu`, `neolms.com`, `microsoftonline.com`, `microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`, `msauth.net`, `msftauth.net`, `windows.net`; else cancel in `OnNavigationStarting`, open externally.
- `StartCrawl`: JS `a[href="/log_in/form"]` -> "Log in to eLMS first". `RefreshCookiesAsync` builds `name=value; ...`; `cookieProvider` returns it only for https `sti.edu`/`*.sti.edu` (`IsStiCookieHost`).
- `HandleNavigationCompletedAsync`: `/log_in`, `login.microsoftonline` or login link on home -> `StopCrawlForLogout` (clears `_autoCrawlStarted`).
- `user_dashboard`: regex `/user/(show|information|enrolled|completed)/(\d+)`; differs from stored `last_user_id` -> `DemoteAll(-1)` + clear WebView disk cache; write id only on change (else every dashboard visit rewrites `settings.conf`). Auto-crawl once per session if `AutoCrawl`.
- Interception (`WireWebViewEvents`: filter `*`/all; `OnWebResourceRequested` on UI thread): GET only. `block_images`: image not in store -> `204`. Cache-first or `!SiteCrawler.HasInternet()` -> `Open(url)`; hit -> `200 OK` + stored `Content-Type`; miss -> network.
- `OnNavigationCompleted`: failure except `OperationCanceled` -> offline panel (Retry hides + reloads), even if page is cached.
- External (`OnNewWindowRequested`/`OnNavigationStarting` -> `OpenExternal`): http/https/mailto; failure `ShowExternalLinkFailed` (Copy link; web: Open inside, one-shot `ConsumeOpenInside`).
- Theme: `ThemeWatcherScript` (mutations, 150 ms debounce, `{stielmsTheme}`) + 2 s timer; body luminance -> DWM dark title bar (attr 20, fallback 19) + dark scrollbars.
- `OnProcessFailed`: renderer exit reloads; unresponsive or browser exit -> message box; else log.

## 4. Crawling

- `StartCrawl` needs WebView, internet, session; seed = current or home URL. Callbacks `Progress(cached, queued, paused, note)` -> title; `Finished(reason, cached)` -> reset title + summary box unless superseded or hidden.
- `RunAsync`: 1 worker if `ProcessorCount <= 2` else 2. Loop: pop `SortedSet` (priority, FIFO); stop "Page limit reached" at 20,000; cached -> `WalkCached`; `WifiOnly` without Wi-Fi/Ethernet -> requeue 500 ms; no internet -> requeue 5 s; fetch; 429/503 -> requeue, 30 s; store (`Put`), extract markup/CSS links, sleep 750 ms.
- `FetchAsync`: static `HttpClient`, auto-decompression, redirects and cookies disabled; manual redirects (max 10) re-evaluating cookie provider per hop (auto-follow would leak `Cookie` cross-host). Login or `/log_in` redirect -> "Session expired - log in again". Non-200 dropped. MIME from header/extension; `ShouldCache`. Body cap 10 MB (large off) else store limit; check `Content-Length` first.
- `Enqueue`: http(s) `elms.sti.edu`/`*.sti.edu`; skip logout/delete/auth/language/account; strip fragment; `Canonicalize` drops `section_id`, `excalibur-click`; FNV-1a 64 dedupe; max 100,000.

| Category | Priority | Keep class |
| --- | --- | --- |
| `CatEnrolled` (courses, dashboard, student) | 0 | 7 |
| `CatMessages` | 1 | 6 |
| `CatNotifications` | 2 | 5 |
| `CatTodo` | 3 | 4 |
| `CatCalendar` | 4 | 3 |
| `CatFiles` | 5 | 2 |
| `CatFinished` | 6 | 0 |
| `CatOther` | 7 | 1 |

Finished: 5+ digit ids from course/class/lesson links on `/user/completed/` pages; later URLs containing them are finished. Works only after such a page is fetched; with finished caching off they're treated as enrolled.

## 5. Offline store

`Lazy` singleton at `offline-cache` (internal dir ctor = test seam). Index: `url \t file \t mime \t time(Unix ms) \t size(plain) \t keepClass \t encoding` (0 raw, 1 legacy gzip/zlib/deflate, 2 zstd-dict); 5/6-column lines: keepClass 0, raw; unknown encoding = raw; invariant culture (shared format never follows machine locale). `Bytes`/limit use payload file length. Payload name = lowercase SHA-1 of stored bytes (dedupe).

- Compression: textual (`text/`, html, xml, json, javascript, css, svg) zstd 3 + embedded dict if smaller; else raw. `[ThreadStatic]` contexts (not thread-safe; dict load dominates). Code 1 sniffed.
- `LimitBytes = max(1, CacheLimitMb) * 1 MB` (default 500), snapshotted once per `Put` so put and its eviction agree if the setting changes mid-call. Eviction: older than 30 days (`TtlMs`), then keep class, then oldest; only when over limit or `ApplyLimit`. `Put` rejects > limit. Inflation cap `max(64 MB, LimitBytes)` (corrupt/hostile file can't OOM); rented `ArrayPool<byte>`.
- `EnsureLoaded`: parse under I/O lock, tolerate CRLF, require 40 lowercase hex names (path safety), skip bad lines, sweep unreferenced, drop missing payloads; failed read retried next call.
- `Put`: compress/hash unlocked; under `_ioLock`: atomic thread-suffixed temp write (skip if hash exists), index update, evict, append line, delete unreferenced, compact when stale > `max(64, live/4)`. Self-eviction -> false, no line. Eviction: linear victim scan, full sort after 32.
- Locks: `_lock` (index; never during I/O), `_ioLock` (writes); order `_ioLock` -> `_lock` (`Put`, `RemoveMatching`, `Clear`). Reads take `_lock` only, open with `FileShare.Read | FileShare.Delete`.
- `Open`: stream + MIME; raw = `FileStream`, compressed inflated to `MemoryStream` (WebView2 needs seekable `IStream`). `Open`/`Read` share `Decode` so serving and crawling can't drift. No age check when serving; always `200 OK`.
- Users: `Has`/`Open` interception; `Read`/`MimeOf`/`Put` crawler; `VisitEntries` sizes; `RemoveMatching` prune; `DemoteAll` account switch; `ApplyLimit` dialog; `Clear` menu.

## 6. Settings and menu

`settings.conf` `key=value` (Android keys), invariant ints. `Save`: temp + `File.Replace`/`Move` (crash can't truncate); failures logged, value kept in memory; if `Init` failed, memory only.

| Key | Property | Default |
| --- | --- | --- |
| `cache_first` | `CacheFirst` | false |
| `block_images` | `DataSaver` | false |
| `wifi_only` | `WifiOnly` | true |
| `auto_crawl` | `AutoCrawl` | false |
| `debug_log` | `DebugEnabled` | false |
| `cache_limit_mb` | `CacheLimitMb` | 500 |
| `last_user_id` | string | "" |
| `cache_*` (16, see ARCHITECTURE.md) | `SiteCrawler.Config` | true except `cache_finished` |

System menu ids from `0x3000` step `0x10` (low 4 bits reserved), cache items `0x3100 + i*0x10`; `WM_SYSCOMMAND & 0xFFF0`; `WM_INITMENU[POPUP]` sync checks; `WM_NCDESTROY` detach/destroy (`RemoveSystemMenuPopups`, else dangling handles). Items: Refresh, Cache site, Stop caching, Cache-first mode, Data saver, Auto-crawl, Wi-Fi Cache only, What to cache (with sizes), Cache limit..., Clear cache, Debug logging, Debug log. Tray reuses ids via `_trayCommands` -> `HandleSystemMenuCommand`; Exit sets `_exitRequested`.

Dialogs: cache limit `TrackBar` 1-80 x 100 MB, OK runs `ApplyLimit` on worker; debug log dump + state, Copy/Save; unchecking a type: Delete/Keep confirm with size.

## 7. Concurrency and limits

UI thread: events, menus, interception. Workers 1-2 tasks on `_queueLock` (`Monitor.Wait/PulseAll`), cancel `_cts`. `AppSettings.Lock`, `DebugLog.Lock`, `_completedIds` own state.

| Limit | Value |
| --- | --- |
| `DelayMs` | 750 ms |
| `MaxPages` / `MaxSeen` | 20,000 / 100,000 |
| `LargeFileBytes` | 10 MB |
| `MaxRedirects` | 10 |
| Rate-limit backoff | 30 s |
| Pause poll | 500 ms (Wi-Fi), 5 s (offline) |
| Network probe memo | 1 s internet, 2 s Wi-Fi/Ethernet |
| Theme probe | 2 s, 150 ms debounce |
| WebView disk cache | 100 MB |

Perf: index parsed once on startup worker; `SortedSet` queue; hash dedupe; 80 KB pooled buffers; amortized compaction (comment: 6.2 ms/put at limit vs 1.9 below, 2k entries); sizes computed only when submenu opens. Open `TODO(F31)`: store lookups and full inflation run on UI thread (use deferral); large text pages worst.

## 8. Build, test, CI

- StoreCheck (`cd tests/StoreCheck; dotnet run -c Release`): links real `OfflineStore.cs`, `AppSettings.cs`, `DebugLog.cs`; writes GUID dir under `%TEMP%\opencode\storecheck`. Covers zstd round trip/reload, code-1, CRLF, byte totals, dedupe, raw, 6-column, shared-file eviction, self-eviction, deferred compaction, missing/corrupt payloads, `RemoveMatching`, `DemoteAll`, `ApplyLimit` (sort path), TTL-first, `Clear`, concurrency, settings defaults, `DebugLog` (6 assertions). Run manually after store changes.
- `build-msi.ps1`: validates `major.minor.build` (first two <= 255, build <= 65535), stops running `STIeLMS.exe`, publishes `out/win-single`, WiX build, asserts `ProductVersion` = `-Version`, copies MSI, publishes `out/STIeLMS-setup.exe`. Prefers `%USERPROFILE%\.dotnet\dotnet.exe`.
- MSI: per-machine `Program Files\STI eLMS`, stable `UpgradeCode`, per-version `ProductCode`, blocks downgrade; runtime check via directory + HKLM/HKCU; WebView2 only mentioned in message. Setup: extract to random temp, `msiexec /i` forwarding args, 30 min timeout.
- CI `windows` matrix: x64/x86 `windows-latest`, arm64 `windows-11-arm`; .NET 8 + WiX 5.0.2; StoreCheck (x64/arm64); `build-msi.ps1 -Version 0.1.<run_number> -AppVersion <release tag minus v, may add .attempt> -Arch`; install/uninstall (x64/arm64); uploads `out/win-single` (ZIP) + MSI/setup; release job repackages as per-arch ZIPs and installers.

## 9. Maintenance tasks

1. Cache category: `MainForm.CacheItems`, `SiteCrawler.Config` (+`FromSettings`), `ShouldCache`, `MainForm.CacheKeyFor`; page category: `CategoryOf`, `KeepClassOf`. Same key as Android.
2. Limits: constants atop `SiteCrawler`; workers from `ProcessorCount`.
3. Store format: `IndexLine`/`EnsureLoaded`, new columns optional and last, legacy test in StoreCheck, coordinate with Android.
4. Dictionary: replace `assets/elms-dict.zstd` (embedded by app + check), clear cache.
5. Packages: edit `PackageReference`, restore, commit lock file.
6. Menu command: 16-aligned id, `OnHandleCreated`, `HandleSystemMenuCommand`, `SyncSystemMenuChecks`, `AddTrayCommand` + `SyncTrayMenuChecks`.
7. WebView debug: `STIELMS_DEBUG_PORT` -> `--remote-debugging-port`; DevTools Debug builds only.
8. Release: `build-msi.ps1 -Version x.y.z [-AppVersion] [-Arch]`; `-AppVersion` (default `-Version`) sets the exe assembly version the update check compares.

## 10. Gotchas and known limitations

- Open audit items: PLATFORM_GUIDE.md.
- `Local\` mutex: two logon sessions of one user can share `%LOCALAPPDATA%` cache.
- Stale index lines persist until compaction; load drops only missing payloads, so an evicted URL sharing a payload can reappear after restart and exceed the limit until next `Put`/`ApplyLimit`.
- Cache-limit dialog clamps smaller hand-edited values to 100 MB.
- `CacheKeyFor` has no `cache_finished`/`cache_large_files`: finished pages count as Enrolled (unchecking Finished prunes nothing; unchecking Enrolled can delete them).
- Link extraction assumes UTF-8 (stored bytes untouched).
- No age check when serving (old pages still served offline).
- Data saver blocks only uncached images; non-GET never intercepted/crawled.
- "Large files" is only a crawler cap toggle; no stored bytes of its own.
- Demoted (`-1`) entries stay on disk and readable until evicted (deliberate trade-off noted in code).
