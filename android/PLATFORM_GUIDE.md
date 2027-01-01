[← Back to README](../README.md)

# Android (primary)

Native WebView wrapper, package `ph.sti.elmscache`, minSdk 21 (Android 5.0), targetSdk 34, compileSdk 35; only third-party runtime dep: zstd-jni. `allowBackup` off (cache and prefs excluded from Auto Backup). Internals: [DEVELOPMENT.md](DEVELOPMENT.md).

## Build and install

JDK 17+, Android SDK (`local.properties`).

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
.\gradlew assembleDebug  # or assembleRelease (minified, signed with the debug key)
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Output: `app/build/outputs/apk/{debug/app-debug.apk,release/app-release.apk}`.

## User-facing behavior

- Entra ID login stays in-app (normal Chrome UA, third-party cookies, popups forward only http(s)); session persists.
- Floating draggable menu button (edge-snap, idle fade, hide/restore via side handle) opens a bottom sheet: Refresh, Cache site, Stop caching, Cache-first mode, Data saver, Auto-crawl, Wi-Fi Cache only, "What to cache" (Enrolled course, Finished course, Messages, Notifications, To-do, Calendar, Files and uploads, Other pages, Images, Styles, Scripts, Documents, PDF, Video, Audio, Large files (over 10 MB)), Cache limit, Clear cache, Debug log, Check for updates, Hide floating button.
- "What to cache": all on except Video, Finished course; shows stored size per type; unchecking stops caching, prunes queue, offers deletion.
- Updates: checks GitHub Releases at launch, daily and on demand; notifies once per new version; never installs by itself. Android 13+ asks for notification permission at first launch.
- Offline: cached pages served; else fallback screen with Retry.
- Store cap 500 MB default (Cache limit 100 MB-8 GB). Wi-Fi drop or low memory pauses the crawl. Crawl/eviction rules: DEVELOPMENT.md, [../ARCHITECTURE.md](../ARCHITECTURE.md).
- Unopenable link: dialog with "Copy link" (+ "Open inside the app" for web, only if the user chooses; never automatic).
- WebView engine missing/disabled: guidance to update Android System WebView/Chrome; nothing auto-installed.
- Auto-crawl (off by default) starts on dashboard if charging or battery >= 15%. Wi-Fi Cache only gates auto-crawl (hotspot counts as Wi-Fi; metered not detected); manual "Cache site" ignores it.
- Crawl runs as foreground service (progress, ETA, storage, Stop). API 36+ can show a Live Updates chip (cached count / "Paused"); OPPO/ColorOS needs "Show Live Updates on Live Alerts" enabled.

## Verification (describes audited commit, not necessarily current code)

- Cycle 1 (Android 10, API 29): 11/11 (debug/release builds, install, 3 cold launches 754-791 ms, menu, debug dialog, 1,555 files / 248 MB, no crashes).
- Cycle 2: 13/13 (builds, 3 cold launches 581-631 ms, menu, debug dialog, session-expiry self-stop, injected-seed crawl, stop, memory pause, store integrity 1,675 entries / 0 orphans, manifest flags).
- `tools/storecheck` passes; lint 0 errors, no NewApi.
- Unverified: login/Entra popup/account switch, API 21 runtime (need credentials / API 21 device). Open low-severity items: DEVELOPMENT.md section 11.
