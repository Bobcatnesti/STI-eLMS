# Android app (primary target)

Native WebView wrapper; the only third-party runtime dependency is zstd-jni.

- Package: `ph.sti.elmscache`
- minSdk 21 (Android 5.0), targetSdk 34, compileSdk 35
- Single activity: `app/src/main/java/ph/sti/elmscache/MainActivity.java`
- `allowBackup` is off: the offline cache and prefs never leave the device via Auto Backup.

## Build

Requires JDK 17+ and the Android SDK (`local.properties` points at it).

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
.\gradlew assembleDebug  # or assembleRelease (minified, signed with the debug key)
```

Output: `app/build/outputs/apk/debug/app-debug.apk` and
`app/build/outputs/apk/release/app-release.apk`.

## Install

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## Behavior

- Floating, draggable menu button (snaps to the nearest side, fades when idle,
  can be hidden and brought back with the side handle). Tapping it opens the
  menu in a popup anchored to the button. The menu has:
  Refresh, Cache site, Stop caching, Cache-first mode, Data saver (block
  images), Auto-crawl, Wi-Fi Cache only, "What to cache" (Enrolled course,
  Finished course, Messages, Notifications, To-do, Calendar, Files and
  uploads, Other pages, Images, Styles, Scripts, Documents, PDF, Video, Audio,
  Large files (over 10 MB)), Cache limit, Clear cache, Hide menu button and
  Debug log.
- Cache-type defaults: everything on except Video and Finished course.
- Microsoft Entra ID login is kept inside the app (normal Chrome user agent,
  third-party cookies, popup handling that forwards only http/https URLs into
  the main view), so the session lands in the WebView cookie jar and persists.
- Offline fallback screen with Retry when the page is not cached and the
  network is down.
- A link no app can open is never swallowed: a dialog shows the URL with
  "Copy link", and http/https links also offer "Open inside the app" (the
  user must choose it - an external link is never redirected into the app
  automatically).
- If Android's WebView engine is missing or disabled, the app shows guidance
  (update Android System WebView / Chrome from the Play Store) instead of
  crashing. Nothing is ever installed automatically.

## Offline crawler

- Breadth-first crawl of `elms.sti.edu` using the logged-in session. Only
  `https://` URLs on STI hosts are queued (seeds included); session cookies are
  only attached to `*.sti.edu` requests. Pages and assets are stored in
  `filesDir/offline-cache` with a 500 MB default cap (Cache limit: 100 MB to
  8 GB).
- Eviction uses keep classes, not plain age: when the store is full, finished
  courses go first, then other pages, files, calendar, to-do, notifications,
  messages, and enrolled-course pages last; ties are broken oldest-first.
  Entries demoted after an account switch are evicted before everything else.
  Entries older than 30 days (TTL) are evicted before all of the above - but
  nothing is ever deleted on a timer, only when something new needs the space.
- "What to cache" shows the stored size per category (e.g. `Video (312.4 MB)`).
  Unchecking a category stops future caching and prunes it from the crawl queue;
  a confirmation then offers to delete its already-cached data immediately.
- **Wi-Fi only** (auto-crawl): every request re-checks that the active network
  is Wi-Fi with internet. A phone hotspot counts as Wi-Fi (it is a Wi-Fi
  transport), and metered Wi-Fi is not distinguished - the check is transport
  based. If the network drops it pauses and waits. A manual "Cache site" start
  ignores the Wi-Fi-only setting (explicit user consent).
- Starts automatically after the dashboard loads when Auto-crawl is on (off
  by default) and the battery is charging or at least 15%, or from the menu.
  Incremental: URLs already cached are not downloaded again, but their links
  are still walked.
- Crawl limits: normal devices 20000 pages / 100000 seen URLs / 750 ms
  politeness delay / 2 workers; weak hardware (low-RAM device or memory class
  <= 192 MB) 4000 / 15000 / 1500 ms / 1 worker. The delay triples while the app
  is in the background.
- Memory-pressure aware: the crawl pauses when Android reports low memory and
  resumes when it clears, or automatically after at most 60 s.
- The crawl runs in a foreground service with an ongoing notification
  (progress, ETA, storage and a Stop action). On Android 16 (API 36) and newer
  the system can show it as a Live Updates chip with the comma-grouped cached
  count (or "Paused"); older releases show a plain progress bar. On
  OPPO/ColorOS firmware, the per-app "Show Live Updates on Live Alerts" setting
  must be enabled for the chip to render.
- Markup and CSS stay in memory (they are small and needed for link
  extraction); everything else - images, PDFs, video, audio, files - is
  streamed straight to disk, so large files never sit in the heap.
- Cached copies are served back to the WebView when offline or in cache-first
  mode, so previously crawled parts of the site stay browsable.
- Text-like payloads (HTML, CSS, JS, JSON, XML, SVG) are stored zstd-compressed
  with a trained eLMS dictionary (`assets/elms-dict.zstd`, staged into the APK
  from the repo root) and decompressed when served; a payload that does not
  shrink is stored raw, and already-compressed types (images, video, audio,
  PDF, ZIP) are stored as-is. Payload files are named by the SHA-1 of their
  stored bytes, so identical responses from different URLs are stored once and
  a file is deleted only when no index entry references it. The TSV index has
  a trailing encoding column - 0 raw, 1 legacy compressed (gzip, zlib or raw
  deflate), 2 zstd+dictionary - and indexes without it (old caches) still load.
- Standalone checks live in `tools/storecheck` (`run.ps1`): it compiles the
  real `OfflineStore.java` against Android stubs and verifies zstd round
  trips, legacy code-1 entries, dedupe, eviction and concurrent access on the
  desktop JVM, then compiles the real `DebugLog.java` against a tiny
  `android.util.Log` stub and checks that disabling clears the log, disabled
  writes stay out, and only the newest 300 lines are kept.

## Audit notes

Recorded during the repository audits; they describe the audited commit, not
necessarily the current code.

Verified dynamically:

- Cycle-1 phone checks (Android 10, API 29): 11/11 passed - debug and release
  builds, install, cold launches at 754-791 ms over three runs, floating menu,
  debug log dialog, 1,555 cached files / 248 MB, no crashes.
- Cycle-2 re-verification: 13/13 executed checks passed (builds, three cold
  launches at 581-631 ms, menu, debug dialog, session-expiry self-stop,
  injected-seed crawl, stop, memory pause, store integrity with 1,675 entries
  and 0 orphans, manifest flags).
- `tools/storecheck` passes; lint reports 0 errors and no NewApi findings.

Not verified: login/Entra popup/account switch and the API 21 runtime need
credentials or an API 21 device. Open low-severity items are tracked in
`DEVELOPMENT.md` (section 11).
