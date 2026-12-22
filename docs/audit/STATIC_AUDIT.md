# Static audit - cycle 1

Read-only inspection by three independent audit agents, consolidated by
the primary agent. Full per-line tables were returned by the agents; this
document keeps every finding ID, the important ones in full, and the rest
as one-line entries.

Scope: `android/`, `windows/`, `ios/`, `macos/`, all Markdown, the CI
workflow. `linux/` was excluded from cycle 1 (a port agent owned it).
Nothing was modified by the audit agents.

## Severity summary

| Platform | Critical | High | Medium | Low | Info |
| --- | --- | --- | --- | --- | --- |
| Android (F-01..F-42) | 0 | 2 | 8 | 20 | 12 |
| Windows (F01..F33) | 0 | 1 | 12 | 18 | 2 |
| Apple (A1..A24) | 0 | 1 | 6 | 14 | 3 |
| Docs (D1..D26) | 0 | 1 | 9 | 9 | 7 |

## Android - the important ones

| ID | Sev | Finding | Disposition |
| --- | --- | --- | --- |
| F-01 | High | Account switch demotes but does not delete the previous user's cache; comment claimed a wipe | BY DESIGN (user chose override), comment to be fixed |
| F-02 | High | Response buffered fully in memory (`Long.MAX_VALUE` limit with Large files on) - OOM risk | Fix in progress (stream to disk) |
| F-03 | Med | `pruneQueue` drains the queue; workers can conclude "done" and the crawl hangs | FIXED (loop 4): pruning flag serializes drain/filter/refill; run loop and workers read the flag before the queue, so a drain is never mistaken for an empty crawl |
| F-04 | Med | Redirected responses stored/parsed under the original URL (wrong relative-link base) | Fix in progress |
| F-05 | Med | `allowBackup=true` exposes cache/prefs to Auto Backup | Fix in progress |
| F-06 | Med | `intent:` URLs can launch arbitrary intents | Fix in progress |
| F-07 | Med | Memory pause may never clear | Fix in progress |
| F-08 | Med | `startForegroundService` from background can throw on Android 12+ | Fix in progress |
| F-09 | Med | Cookie header sent to any host on redirect; `http://` accepted | Fix in progress |
| F-10 | Med | Disk work on the main thread (cache clear, limit, debug dialog) | Fix in progress |

Low/Info IDs (see agent table for details): F-11 popup cleanup, F-12 popup
settings, F-13 unbounded index growth, F-14 non-volatile longs, F-15 bare
response headers, F-16 stream ownership, F-17 GET side effects, F-18
report throttle race, F-19 ACTION_STOP without crawler, F-20 static
crawler retention, F-21 late progress after finish, F-22 unclamped menu
position, F-23 fade not rescheduled, F-24 unknown schemes swallowed,
F-25 download fallback loses cookies, F-26 UTF-8-only decode, F-27 menu
README drift, F-28 crawler numbers drift, F-29 hotspot claim wrong, F-30
debug log shares URLs, F-31 dead code, F-32 duplicated defaults, F-33 FNV
collision risk, F-34 debug-signed release, F-35 no tests, F-36 hardcoded
strings, F-37 dataSync timeout, F-38 no wake lock, F-39 page limit counts
only stored pages, F-40 orphan files, F-41 seed bypasses rules, F-42
completed-course heuristic.

## Windows - the important ones

| ID | Sev | Finding | Disposition |
| --- | --- | --- | --- |
| F01 | High | Account switch leaves the old user's entries served (same root cause as Android F-01) | BY DESIGN, comment + WebView disk cache clear in progress |
| F04 | Med | Non-http(s) URIs from page content go to ShellExecute | Fix in progress |
| F02 | Med | `_completedIds` HashSet written without the readers' lock | Fix in progress |
| F03 | Med | Re-enqueue after pause/429 is a no-op (URL already in `_seen`) | Fix in progress |
| F05 | Med | Cookie header not host-scoped, resent on cross-host redirects | Fix or document in progress |
| F06 | Med | Whole body buffered before the large-file check | Fix in progress |
| F08 | Med | Crawl-start guard across an `await` - two crawlers can start | Fix in progress |
| F09 | Med | `async void` handlers without try/catch | Fix in progress |
| F10 | Med | OfflineStore singleton not thread-safe | Fix in progress |
| F11 | Med | Index file I/O while holding the store lock | Fix in progress |

Low/Info IDs: F07 offline panel on cancelled navigations, F12 index load
exceptions, F13 cookies snapshotted for one URL only, F14 `about:blank`
popup treated as external, F15 index file name path traversal, F16 Clear
deletes index/races Put, F17 system menu handles leaked, F18 checkmarks
need WM_INITMENUPOPUP, F19 offline panel overlap, F20 offline panel
z-order, F21 resize suspend race, F22 only renderer failure handled, F23
Stop cannot cancel delays, F24 in-flight counter outside the lock, F25
"Stopped" on page limit, F26 modal box after close, F27 README toolbar
drift, F28 non-atomic settings write, F29 no global exception handler,
F30 stream leak on failure, F31 UI-thread store I/O, F32 lockfile OK,
F33 battery stub.

## Apple - the important ones

| ID | Sev | Finding | Disposition |
| --- | --- | --- | --- |
| A1 | High | Paused/rate-limited URLs dropped: retry goes through `enqueue` which skips `seen` | Fix in progress |
| A2 | Med | 512 MB URLCache claim does not apply to WKWebView | Fix in progress |
| A3 | Med | Clear cache deletes the store synchronously on the main thread | Fix in progress |
| A4 | Med | Whole response buffered before type/size checks | Fix in progress (best effort) |
| A5 | Med | `autoCrawlStarted` never reset - auto-crawl once per session | Fix in progress |
| A6 | Med | Double-tap can start two crawlers | Fix in progress |
| A7 | Med | macOS has no Back/Home navigation (dead code) | Fix in progress |

Low/Info IDs: A8 cookie filtering, A9 O(n) take(), A10 needless decode,
A11 closure retain cycle, A12 no Auto-crawl toggle, A13 preview temp
files, A14 HTML entities, A15 iPad orientations, A16 no privacy
manifest, A17 missing asset catalog root, A18 crawl seeds from file://
after preview, A19 debug log not reachable, A20 ignored Set-Cookie, A21
optimistic network state, A22 duplicated Swift files, A23 API
availability unverified, A24 Info.plist in sources.

## Documentation findings

| ID | Sev | Finding | Disposition |
| --- | --- | --- | --- |
| D1 | High | Root README platform table omits macOS | FIXED (primary) |
| D2 | Med | Root README says minSdk 24 (actual 21) | FIXED (primary) |
| D3 | Med | "all platforms" feature list contains platform-limited claims | FIXED (primary) |
| D4 | Med | CI never built macOS (audit doc claimed it did) | FIXED (macOS job added) |
| D5-D8 | Med | android/windows README drift | Assigned to the platform fix agents |
| D9-D11, D22, D25 | Low | Apple README drift | Assigned to the Apple fix agent |
| D12 | Low | scripts/assets/docs/.github undocumented | FIXED (repository layout section) |
| D13 | Low | Linux build deps incomplete (libsoup) | Open (Linux) |
| D14 | Info | linux/tests/ undocumented | Open (Linux) |
| D15 | Low | Overlong release-notes lines | Open (cosmetic) |
| D16 | Med | Release published with links to assets that may not exist | BY DESIGN (user asked for "always release"), links are best-effort |
| D17 | Low | brew retry hack | Open |
| D18 | Low | xcodebuild without explicit destination | FIXED (explicit destinations) |
| D19 | Low | sdkmanager licenses failure swallowed | FIXED (step removed, runner ships accepted licenses) |
| D20 | Info | Referenced audit documents missing | FIXED (this document set) |
| D21 | Info | Duplicate cycle number in README table | FIXED |
| D23 | Low | android README uses system gradle instead of gradlew | Assigned to the Android agent |
| D24 | Low | android README has a machine-specific JAVA_HOME | Assigned to the Android agent |
| D26 | Info | "no service worker" claim not verifiable from the repo | Open (external site behavior) |

## Cross-platform patterns (same root cause, many platforms)

1. **Retry lost through the dedupe set** - Android F-03, Windows F03, Apple A1.
2. **Unbounded response buffering** - Android F-02, Windows F06, Apple A4.
3. **Per-account cache isolation** - Android F-01, Windows F01 (by design:
   override instead of delete).
4. **External URI/scheme handling** - Android F-06/F-09, Windows F04/F14.
5. **README drift after rapid feature work** - Android F-27/28/29,
   Windows F27, docs D1-D12.
