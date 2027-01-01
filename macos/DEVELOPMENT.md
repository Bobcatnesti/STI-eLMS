[← Back to README](../README.md)

# macOS code guide

Delta over [iOS code guide](../ios/DEVELOPMENT.md), which documents the five shared files (`SiteCrawler`, `OfflineStore`, `Settings`, `NetworkMonitor`, `DebugLog`; byte-identical, no framework/symlink: fix both) and common WebView/session behavior. Build/usage: [PLATFORM_GUIDE.md](PLATFORM_GUIDE.md).

## Project

Swift 5.9, SwiftUI, AppKit, WebKit, Network, Combine, CryptoKit, UserNotifications. `project.yml` -> `STIeLMSCache.xcodeproj` (git-ignored: `*.xcodeproj`, `build/`, `DerivedData/`); target/scheme `STIeLMSCache`; `CODE_SIGN_STYLE: Automatic`, hardened runtime, `COMBINE_HIDPI_IMAGES: YES`, local defaults `MARKETING_VERSION` 1.0 / `STI_ELMS_RELEASE_TAG` `v0.0.0-dev`, macOS 12.0, `AppIcon` (16-1024 PNGs). `Info.plist`: `NSHighResolutionCapable`, `NSPrincipalClass=NSApplication`, `LSMinimumSystemVersion`, `STIElMSReleaseTag`; no ATS exceptions; no entitlements file. `PrivacyInfo.xcprivacy` as iOS.

Platform-specific: `ReleaseUpdateChecker` (+ `AppLifecycleDelegate`), `STIeLMSCacheApp`, `ContentView`, `WebView`, `DebugLogView`, `Info.plist`, `PrivacyInfo.xcprivacy`.

## Differences from iOS

- App: same `init()` steps; `WindowGroup("STI eLMS")`, frame min 480x640, ideal 1024x768; `@NSApplicationDelegateAdaptor(AppLifecycleDelegate)`; no termination handler (previews cleaned next launch).
- `WebController`: `preferredContentMode = .desktop`, magnification, swipe back/forward; publishes `currentURL`, `isOffline`, `canGoBack`, `canGoForward` (refresh on commit/finish/failure), `accountNotice` ("New account - old cached pages will be replaced"), `downloadStatus`.
- `WebView`: `NSViewRepresentable`, empty `updateNSView`.
- Session: Entra ID completes in the web view (same internal-host list as iOS); login/account detection, cookie jar as iOS.
- Account check `checkAccount`; crawler cookies written back via `WebController.storeCookies`.
- External: `NSWorkspace`; `NSAlert` Copy Link / Open in App. Only loaded pages are recorded as retry target.
- Downloads: user Downloads folder, `name (1).ext`.
- Theme: `NSAppearance` `darkAqua`/`aqua`; same luminance logic.
- Data saver rule `data-saver-images` (`.*`, image), compiled once per process.
- WebContent crash: 3rd consecutive resets counter + "Browser engine stopped" alert.
- Failure fallback also requires `lastRequestedURL ?? webView.url` to be http(s).
- `userAgent` read asynchronously at init for the crawler.
- Nav buttons `.borderless` with tooltips.
- Clear cache (with the offline store) types: `WKWebsiteDataTypeDiskCache`, `MemoryCache`, `OfflineWebApplicationCache`.
- `ContentView` overlays: offline panel, top-leading nav, top-trailing `CacheMenu` (`slider.horizontal.3`, no Refresh item), bottom-leading status capsule (downloads over crawl: "Caching: N cached, M queued"; finish "<reason> - N pages cached").
- Cache limit sheet 420 pt wide. Store falls back to temp dir if Application Support unavailable.
- Debug sheet >= 560x420, selectable monospace; `NSButton` + `NSSharingServicePicker` (`ShareLink` needs macOS 13); `NSSavePanel` `debug-log.txt`; Close = cancel action.
- Low-memory crawler branch (<= 3 GiB: 1 worker, 1.5 s, lower caps) practically never triggers on Macs.

## Update check (`ReleaseUpdateChecker`)

- Launch: request notification permission, then check; repeat every 12 h while running and on every `applicationDidBecomeActive` (no throttle).
- `GET api.github.com/repos/Bobcatnesti/STI-eLMS/releases/latest` (12 s timeout); compares numbers in `tag_name` with `STIElMSReleaseTag` (local build sees any release as newer).
- Notification once per tag (`STIeLMS.lastNotifiedRelease`), only if authorized/provisional; tap opens the release page. No install, no menu item.

## CI

No test target. Job `macos` (`macos-26-intel`): XcodeGen 2.49.1 (SHA256-pinned); `xcodebuild -project STIeLMSCache.xcodeproj -scheme STIeLMSCache -configuration Release -destination 'platform=macOS' ARCHS="arm64 x86_64" ONLY_ACTIVE_ARCH=NO -derivedDataPath build CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO` plus `MARKETING_VERSION=0.1.<run>`, `CURRENT_PROJECT_VERSION=<run>`, `STI_ELMS_RELEASE_TAG`; `lipo` verifies arm64 + x86_64; `hdiutil` UDZO `STIeLMS.dmg`; released as `STIeLMS-<tag>-macos.dmg` (notes: right-click -> Open). `project.yml` TODO: availability never compiler-checked for macOS 12; never run locally.

## Maintenance

Shared tasks: iOS guide section 8. Version: set by CI; `project.yml` holds local defaults (`Info.plist` reads build settings). Icon: replace PNGs by hand. macOS-only capabilities go in `WebView`/`ContentView`. Cache limit range: `CacheLimitView`, `OfflineStore.limitBytes`, `Settings.cacheLimitMb`.

## Gotchas and known limitations

All [iOS gotchas](../ios/DEVELOPMENT.md#9-gotchas-and-known-limitations) apply (best-effort offline, encoding 2 unreadable, buffered downloads, lossy cookie snapshot, demote-not-wipe, "You're offline" for non-network errors). Also: `index.tsv` keeps stale lines until compaction (in-memory index is authoritative); delegate witnesses become errors under Swift 6; and:

- Never built on a local Mac: expect compiler fixes on first build.
- "Wi-Fi Cache only" needs `.wifi`/`.wiredEthernet`: hotspot/USB tether pauses.
- No App Sandbox entitlement: add before Mac App Store.
- `ShareLink` unavailable on macOS 12.
