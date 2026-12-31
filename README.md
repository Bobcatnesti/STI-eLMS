# STI eLMS

Unofficial native clients for STI's NeoLMS at https://elms.sti.edu/. Five platform implementations share a storage and behavior contract; there is no shared runtime. Android is the primary port.

| Platform | Implementation | CI artifacts |
| --- | --- | --- |
| Android | Java, Android WebView | Universal APK |
| Windows | .NET 8 WinForms, WebView2 | Per-architecture ZIP, MSI and setup EXE |
| Debian / Ubuntu | C, GTK3, WebKitGTK 4.1 | x86-64 / ARM64 binary and DEB |
| Flatpak | Linux port, GNOME Platform 46 | x86-64 / ARM64 Flatpak |
| iOS | SwiftUI, WKWebView | Unsigned IPA and universal simulator app |
| macOS | SwiftUI, WKWebView | Universal DMG |

## Behavior

- The embedded WebView owns the persistent STI / Microsoft Entra session. The app does not collect or store passwords.
- A session-aware crawler caches STI content in a local, deduplicating store. Cache categories, retention priorities and size limits are configurable.
- Android and Windows intercept GET requests and can serve cached resources directly. WebKitGTK and WKWebView cannot provide equivalent HTTPS interception; their offline fallback is limited to a cached main document.
- Release checks notify about GitHub releases. Installation is manual.

## Documentation

- [Architecture](ARCHITECTURE.md): cross-platform contracts, cache format and limitations.
- [Maintenance](MAINTENANCE.md): toolchains, CI, tests and change checklist.
- [Agent rules](AGENTS.md): repository invariants and required checks.
- [Open work](FIX.md): verified defects and security work.
- Platform code/build guides: [Android](android/DEVELOPMENT.md), [Windows](windows/DEVELOPMENT.md), [Linux](linux/DEVELOPMENT.md), [iOS](ios/DEVELOPMENT.md), [macOS](macos/DEVELOPMENT.md).

A root .env file may be used for manual testing. It is git-ignored; never print, commit or embed its credentials.
