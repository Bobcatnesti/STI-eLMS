# STI eLMS Cache

Multi-platform wrapper for **https://elms.sti.edu/** that keeps the HTTP cache and the
login session so repeat visits download as little data as possible.

The site is NeoLMS behind Microsoft Entra ID SSO and has no service worker of its own,
so each wrapper app provides the caching layer itself (persistent WebView profile +
cookie jar + a cache-first / data-saver switch).

## Platform status

| Platform | Folder | Stack | Status |
| --- | --- | --- | --- |
| Android (primary) | `android/` | Native WebView, Java, Gradle, minSdk 24 | APK builds here |
| Windows | `windows/` | .NET 8 WinForms + WebView2 | Builds on Windows |
| Linux | `linux/` | GTK3 + WebKitGTK 4.1, C | Builds on Linux |
| iOS | `ios/` | SwiftUI + WKWebView, XcodeGen | Requires a Mac with Xcode |

## Features (all platforms)

- Persistent session: log in once (including the Microsoft Entra ID redirect flow)
  and stay logged in between launches.
- Network-first caching: fresh dashboard data when online, cached pages when
  offline or when the network fails.
- External links (helpdesk, social, etc.) open in the system browser.
- Downloads keep the session cookies (Android/Windows wrappers).

## Configuration

- `.env` (repo root, git-ignored) holds the account used for manual testing only.
  Credentials are **never** compiled into any app.

## Build

Each platform folder has its own README with exact commands.
