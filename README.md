# STI eLMS

Multi-platform wrapper for **https://elms.sti.edu/** that keeps the HTTP cache
and the login session so repeat visits download as little data as possible.

The site is NeoLMS behind Microsoft Entra ID SSO and has no service worker of
its own, so nothing beyond the browser's ordinary HTTP cache is available
offline. Each wrapper app provides the caching layer itself: a persistent
WebView profile plus cookie jar, an offline crawler, and cache-first /
data-saver switches. It is an independent client, not an official STI
product.

## The approach

Each platform is a native WebView shell that does three things:

1. **Keeps the session.** A persistent WebView profile plus cookie jar means
   the student logs in once (including the Entra ID redirect flow) and stays
   logged in between launches.
2. **Caches deliberately.** An offline crawler walks the site with the same
   session, in a priority order, and stores pages and assets in the app's own
   offline store with per-type toggles, storage sizes and a size limit.
3. **Serves what it stored.** Cached content is served when offline or in
   cache-first mode; data saver blocks images.

## Features

Shared by all wrappers:

- Persistent session through the Microsoft Entra ID redirect.
- Network-first browsing with cached fallback when offline.
- Offline crawler with a priority order (course content, messages,
  notifications, to-do, calendar, files, finished courses, rest), per-type
  toggles, per-category storage sizes and a configurable limit.
- Text payloads compressed at rest (zstd with a trained eLMS dictionary where
  the platform provides it, zlib on Apple), content-hash dedupe, 30-day TTL
  entries evicted first, per-account cache demotion.
- External links open in the system browser; eLMS and Microsoft login hosts
  stay in the app. Links nothing can open show a copy/open dialog instead of
  being swallowed.
- Crawls require a login, stop on logout or session expiry, and can pause on
  Wi-Fi-only mode.
- Debug logging, viewable and savable from the app.

Platform differences:

- Background crawl: an Android foreground service, a tray icon on Windows,
  worker threads on Linux, foreground only on iOS/macOS.
- Transparent offline serving is only possible in the Android and Windows
  wrappers; Linux and Apple can show cached pages best-effort.
- Downloads are handled on Android, Windows (WebView2 default), Linux and
  Apple (WKDownload delegate).

## What it is not

- Not a general-purpose browser: it is bound to the eLMS and Microsoft login
  hosts.
- Not a VPN or proxy: the crawler uses the student's own logged-in session.
- Not a credential store: passwords are typed into the site's own login flow.

## Platform status

| Platform | Folder | Stack | Status |
| --- | --- | --- | --- |
| Android (primary) | `android/` | Native WebView, Java, Gradle, minSdk 21 | Universal APK, tested on a phone |
| Windows | `windows/` | .NET 8 WinForms + WebView2 | MSI + EXE installers (x64/x86/ARM64) |
| Linux | `linux/` | GTK3 + WebKitGTK 4.1, C | Ubuntu-built binary + Debian/Ubuntu-family `.deb`; Flatpak (x86-64/ARM64) |
| iOS | `ios/` | SwiftUI + WKWebView, XcodeGen | IPA (unsigned) + universal simulator zip, built in CI |
| macOS | `macos/` | SwiftUI + WKWebView, XcodeGen | DMG (universal), built in CI |

## Getting started

Each platform folder has a `PLATFORM_GUIDE.md` with the exact build, install
and usage commands. The short version:

| Platform | Build |
| --- | --- |
| Android | `cd android` then `.\gradlew assembleDebug` on Windows or `./gradlew assembleDebug` on macOS/Linux (JDK 17+, Android SDK) |
| Windows | `dotnet build windows/STIeLMSCache.Win -c Release` (.NET 8 SDK) |
| Linux | `cd linux` then `make` (GTK3, WebKitGTK 4.1, libsoup 3, libzstd) |
| iOS / macOS | `cd ios` (or `macos`), `xcodegen generate`, build in Xcode |

`.env` (repo root, git-ignored) holds the account used for manual testing
only. Credentials are **never** compiled into any app.

## Repository layout

| Path | Contents |
| --- | --- |
| `README.md`, `ARCHITECTURE.md`, `MAINTENANCE.md` | project, design and maintenance documentation |
| `android/`, `windows/`, `linux/`, `ios/`, `macos/` | one wrapper per platform, each with `PLATFORM_GUIDE.md` and `DEVELOPMENT.md` |
| `packaging/` | installer build scripts (.deb, MSI, Flatpak) |
| `scripts/` | helper scripts, e.g. `make-icons.ps1` |
| `assets/` | source STI logo and the trained `elms-dict.zstd` compression dictionary |
| `.github/` | CI workflow that builds every platform and publishes releases |

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) - how the wrappers are built, shared
  design, data flow, platform differences, technical decisions.
- [MAINTENANCE.md](MAINTENANCE.md) - toolchains, build and test commands,
  releases, common tasks, troubleshooting, known limitations, audit process.
- Platform guides: [Android](android/PLATFORM_GUIDE.md),
  [Windows](windows/PLATFORM_GUIDE.md), [Linux](linux/PLATFORM_GUIDE.md),
  [iOS](ios/PLATFORM_GUIDE.md), [macOS](macos/PLATFORM_GUIDE.md).
- Platform code guides: [Android](android/DEVELOPMENT.md),
  [Windows](windows/DEVELOPMENT.md), [Linux](linux/DEVELOPMENT.md),
  [iOS](ios/DEVELOPMENT.md), [macOS](macos/DEVELOPMENT.md).

## Releases

Every push to `main` (except Markdown-only changes) is built by
`.github/workflows/build-release.yml` and, when all build jobs succeed,
published as tag `v0.1.<run_number>` with a
universal Android APK, Windows EXE/MSI/ZIP (x64, x86 and ARM64), Ubuntu-built Linux raw binaries and
Debian/Ubuntu-family `.deb` packages (x86-64 and ARM64), Flatpak bundles
(x86-64 and ARM64),
a universal iOS simulator zip plus an unsigned ARM64 IPA, and a universal
macOS DMG. See [MAINTENANCE.md](MAINTENANCE.md#ci-and-releases) for details.
