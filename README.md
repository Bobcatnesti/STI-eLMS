# STI eLMS

Multi-platform wrapper for **https://elms.sti.edu/** that keeps the HTTP cache and the
login session so repeat visits download as little data as possible.

The site is NeoLMS behind Microsoft Entra ID SSO and has no service worker of its own,
so each wrapper app provides the caching layer itself (persistent WebView profile +
cookie jar + an offline crawler + cache-first / data-saver switches).

## Platform status

| Platform | Folder | Stack | Status |
| --- | --- | --- | --- |
| Android (primary) | `android/` | Native WebView, Java, Gradle, minSdk 21 | APK builds and runs on a phone |
| Windows | `windows/` | .NET 8 WinForms + WebView2 | Builds on Windows (MSI installer) |
| Linux | `linux/` | GTK3 + WebKitGTK 4.1, C | Builds on Linux (.deb installer) |
| iOS | `ios/` | SwiftUI + WKWebView, XcodeGen | Requires a Mac with Xcode |
| macOS | `macos/` | SwiftUI/AppKit + WKWebView, XcodeGen | Requires a Mac with Xcode |

## Features

Shared by the wrappers:

- Persistent session: log in once (including the Microsoft Entra ID redirect flow)
  and stay logged in between launches.
- Network-first caching: fresh dashboard data when online, previously cached
  pages when offline or when the network fails.
- External links (helpdesk, social, etc.) open in the system browser.
- An offline crawler that walks the site and stores pages/assets for offline
  reading, with per-type controls and a configurable storage limit.

Platform differences:

- Downloads keep the session cookies in the Android and Windows wrappers; the
  Apple apps do not handle downloads (WKWebView needs a download delegate).
- Transparent offline serving of every request is only possible in the Android
  and Windows wrappers; Linux and Apple can show cached pages best-effort.

## Configuration

- `.env` (repo root, git-ignored) holds the account used for manual testing only.
  Credentials are **never** compiled into any app.

## Repository layout

| Path | Contents |
| --- | --- |
| `android/`, `windows/`, `linux/`, `ios/`, `macos/` | one wrapper per platform |
| `packaging/` | installer build scripts (.deb, MSI) |
| `scripts/` | helper scripts, e.g. `make-icons.ps1` (regenerates the Android, Linux, iOS and Windows icons) |
| `assets/` | source STI logo used to generate the icons |
| `docs/audit/` | audit reports and findings |
| `.github/` | CI workflow that builds every platform and publishes releases |

## Build

Each platform folder has its own README with exact commands.
