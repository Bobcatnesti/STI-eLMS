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
  Clear cache, Log out.
- Microsoft Entra ID login is kept inside the app (normal Chrome user agent,
  third-party cookies, popup handling), so the session lands in the WebView
  cookie jar and persists.
- Offline fallback screen with Retry when the page is not cached.
