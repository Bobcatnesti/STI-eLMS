# Android app (primary target)

Native WebView wrapper, no third-party runtime dependencies.

- Package: `ph.sti.elmscache`
- minSdk 24 (Android 7.0), targetSdk 34, compileSdk 35
- Single activity: `app/src/main/java/ph/sti/elmscache/MainActivity.java`

## Build

Requires JDK 17+ and the Android SDK (`local.properties` points at it).

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
gradle assembleDebug  # or assembleRelease (minified, signed with the debug key)
```

Output: `app/build/outputs/apk/debug/app-debug.apk` and
`app/build/outputs/apk/release/app-release.apk`.

## Install

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## Behavior

- Menu: Refresh, Open in browser, Cache-first mode, Data saver (block images),
  Clear cache, Log out, Cache site (Wi-Fi only), Stop caching, Clear offline
  cache, Auto-crawl on Wi-Fi.
- Microsoft Entra ID login is kept inside the app (normal Chrome user agent,
  third-party cookies, popup handling), so the session lands in the WebView
  cookie jar and persists.
- Offline fallback screen with Retry when the page is not cached.

## Offline crawler

- Crawls `elms.sti.edu` breadth-first using the logged-in session and stores
  pages/assets in `filesDir/offline-cache` (500 MB cap, oldest-first eviction).
- **Wi-Fi only**: every request re-checks that the active network is Wi-Fi, so
  it never downloads over mobile data or a phone hotspot; it pauses and waits
  for Wi-Fi instead.
- Starts automatically after the dashboard loads on Wi-Fi (toggleable), or from
  the menu. Incremental: URLs already cached are skipped.
- Cached copies are served back to the WebView when offline or in cache-first
  mode, so previously crawled parts of the site stay browsable.
- Weak hardware aware: low-RAM devices get a slower crawl (750 ms delay,
  5 MB file cap, 800 pages instead of 2000); the crawl stops when Android
  signals memory pressure; auto-crawl waits unless charging or battery ≥ 15%.
