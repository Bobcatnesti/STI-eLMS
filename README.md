# STI eLMS

Multi-platform wrapper for **https://elms.sti.edu/** that keeps the HTTP cache
and the login session so repeat visits download as little data as possible.

The site is NeoLMS behind Microsoft Entra ID SSO and has no service worker of
its own, so each wrapper app provides the caching layer itself (persistent
WebView profile + cookie jar + an offline crawler + cache-first / data-saver
switches).

## Platform status

| Platform | Folder | Stack | Status |
| --- | --- | --- | --- |
| Android (primary) | `android/` | Native WebView, Java, Gradle, minSdk 21 | APK, tested on a phone |
| Windows | `windows/` | .NET 8 WinForms + WebView2 | MSI + EXE installers, tested |
| Linux | `linux/` | GTK3 + WebKitGTK 4.1, C | `.deb` + Flatpak, compiled on Ubuntu |
| iOS | `ios/` | SwiftUI + WKWebView, XcodeGen | IPA (unsigned), needs a Mac to build |
| macOS | `macos/` | SwiftUI + WKWebView, XcodeGen | DMG (universal), needs a Mac to build |

## Features

Shared by the wrappers:

- Persistent session: log in once (including the Microsoft Entra ID redirect
  flow) and stay logged in between launches.
- Network-first browsing with cached fallback when offline.
- Offline crawler with a priority order (course content, messages,
  notifications, to-do, calendar, files, finished courses, rest), per-type
  toggles, per-category storage sizes and a configurable limit.
- Text payloads compressed at rest (zstd with a trained eLMS dictionary where
  the platform provides it, zlib on Apple), content-hash dedupe, 30-day TTL
  entries evicted first, per-account cache demotion.
- External links open in the system browser; eLMS and Microsoft login hosts
  stay in the app.
- Crawls require a login, stop on logout/session expiry, and can pause on
  Wi-Fi-only mode.

Platform differences:

- Background crawl: an Android foreground service; a tray icon on Windows.
- Transparent offline serving is only possible in the Android and Windows
  wrappers; Linux and Apple can show cached pages best-effort.
- Downloads are handled on Android, Windows (WebView2 default), Linux and
  Apple (WKDownload delegate).

## Configuration

- `.env` (repo root, git-ignored) holds the account used for manual testing
  only. Credentials are **never** compiled into any app.

## Repository layout

| Path | Contents |
| --- | --- |
| `android/`, `windows/`, `linux/`, `ios/`, `macos/` | one wrapper per platform |
| `packaging/` | installer build scripts (.deb, MSI, Flatpak) |
| `scripts/` | helper scripts, e.g. `make-icons.ps1` (Android, Linux, iOS and Windows icons) |
| `assets/` | source STI logo and the trained `elms-dict.zstd` compression dictionary |
| `docs/` | developer documentation; `docs/audit/` holds the audit reports and findings |
| `.github/` | CI workflow that builds every platform and publishes releases |

## Documentation

Developer docs live in `docs/` - start at [`docs/README.md`](docs/README.md):
`OVERVIEW.md` (what this is), `ARCHITECTURE.md` (how the wrappers are built),
`MAINTENANCE.md` (builds, releases, common tasks) and the audit reports in
`docs/audit/`. Each platform folder has a `DEVELOPMENT.md` code guide next to
its README.

## Build

Each platform folder has its own README with exact commands.
