# Android

## Stack and source map

Java 17 app, Android WebView, single Activity; application ID ph.sti.elmscache. minSdk 21, targetSdk 34, compileSdk 35. CI uses Temurin JDK 21. Runtime dependency: zstd-jni.

| Source | Responsibility |
| --- | --- |
| MainActivity.java | WebView lifecycle, navigation policy, menus, downloads, interception and crawl orchestration |
| SiteCrawler.java | Session-aware priority queue, redirects, fetch, classification and workers |
| OfflineStore.java | TSV index, content-addressed payloads, compression and eviction |
| CrawlService.java | dataSync foreground service |
| UpdateChecker.java / UpdateCheckJobService.java | GitHub release checks and daily job |
| DebugLog.java | bounded diagnostic ring buffer |

The trained dictionary is assets/elms-dict.zstd; Gradle stages it into each APK variant. Build configuration is in app/build.gradle.kts and app/src/main/AndroidManifest.xml.

## Build and verify

From the repository root:

    cd android
    ./gradlew assembleDebug assembleRelease
    pwsh -File tools/storecheck/run.ps1

The store check compiles the real OfflineStore.java and DebugLog.java against desktop stubs. There are no Android unit or instrumentation test targets.

CI builds debug and release APKs and verifies armeabi-v7a, arm64-v8a, x86 and x86_64. The release APK is signed with the debug key for direct testing; it is not Play-ready.

## Platform behavior

- WebView profile stores the persistent session. STI/NeoLMS and Microsoft sign-in hosts stay in-app; external links use Android intents or a user-selected fallback.
- Interception serves stored GET http(s) resources in cache-first/offline mode. Clear cache removes the app store and WebView HTTP cache.
- Crawl runs in a dataSync foreground service. Weak-memory devices use one worker, a longer delay and lower page/URL caps. Manual crawl bypasses the Wi-Fi-only preference; automatic crawl does not.
- Auto-crawl is off by default and gated by dashboard state and battery/charging conditions. Wi-Fi detection is transport-based; metered status is not considered.
- Update checks run at launch, daily via JobScheduler and from the menu. They notify but never install.
- The app disables Android Auto Backup. The WebView profile and offline store are not application-encrypted.

For cross-platform cache semantics and the TSV contract, see [../ARCHITECTURE.md](../ARCHITECTURE.md). Shared checks and invariants are in [../MAINTENANCE.md](../MAINTENANCE.md).
