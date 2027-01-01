# STI eLMS

Unofficial native wrappers for **https://elms.sti.edu/** (NeoLMS + Microsoft Entra ID SSO) that persist login and cache to minimize data use. The site has no service worker, so each app adds its own crawler and offline store.

## Download

**[Get the latest release](https://github.com/Bobcatnesti/STI-eLMS/releases/latest)**, then pick one file. No building needed.

| Your device | File ending in | Note |
| --- | --- | --- |
| Android 5.0+ | `android-universal.apk` | skip the `-debug` one |
| Windows 10/11 | `windows-x64-setup.exe` (also `arm64`, `x86`) | needs [.NET 8 Desktop Runtime](https://dotnet.microsoft.com/download/dotnet/8.0) |
| Ubuntu / Debian | `linux-amd64.deb` or `linux-arm64.deb` | |
| Other Linux | `x86_64.flatpak` or `aarch64.flatpak` | |
| macOS 12+ | `macos.dmg` | unsigned: allow in System Settings > Privacy & Security |
| iPhone / iPad | `ios-unsigned.ipa` | sideload with AltStore or Sideloadly |

## Features

- Persistent session; network-first with cached fallback; cache-first and data-saver (no images) modes.
- Priority crawler with per-type toggles, sizes and limit; compressed, deduplicated store.
- Crawls require login, stop on logout/session expiry, optional Wi-Fi-only pause.
- Store: content-hash dedupe, 30-day-TTL entries evicted first, per-account demotion; zstd + trained eLMS dictionary (raw deflate on Apple).
- eLMS/Microsoft login hosts stay in-app; other links open in the system browser (copy/open dialog if nothing can).
- Debug log viewable and savable in app.
- Update notifications from GitHub releases (manual install).
- Background crawl: Android service, Windows tray, Linux threads, iOS/macOS foreground only. Downloads handled on all platforms.
- Transparent offline serving: Android/Windows only; Linux/Apple best-effort.
- Not a general browser, VPN/proxy or credential store (passwords go to the site's own login).

## Build from source (developers)

| Platform | Stack | Status |
| --- | --- | --- |
| [Android](android/PLATFORM_GUIDE.md) (primary) | Java WebView, Gradle, minSdk 21 | universal APK, phone-tested |
| [Windows](windows/PLATFORM_GUIDE.md) | .NET 8 WinForms + WebView2 | MSI + EXE (x64/x86/ARM64) |
| [Linux](linux/PLATFORM_GUIDE.md) | C, GTK3 + WebKitGTK 4.1 | binary + `.deb`, Flatpak (x86-64/ARM64) |
| [iOS](ios/PLATFORM_GUIDE.md) | SwiftUI + WKWebView, XcodeGen | unsigned IPA + simulator zip (CI) |
| [macOS](macos/PLATFORM_GUIDE.md) | SwiftUI + WKWebView, XcodeGen | universal DMG (CI) |

Only needed to change the code. Build steps: platform links above. Release pipeline: [MAINTENANCE.md](MAINTENANCE.md#ci-and-releases).

## Docs

- [ARCHITECTURE.md](ARCHITECTURE.md): design, data flow, store format, settings.
- [MAINTENANCE.md](MAINTENANCE.md): toolchains, CI, tasks, troubleshooting, limitations, audits.
- [AGENTS.md](AGENTS.md): repo rules, build/test.
- [FIX.md](FIX.md): planned fixes and known bugs.
- Code guides: [Android](android/DEVELOPMENT.md), [Windows](windows/DEVELOPMENT.md), [Linux](linux/DEVELOPMENT.md), [iOS](ios/DEVELOPMENT.md), [macOS](macos/DEVELOPMENT.md).

`.env` (root, git-ignored): manual-test account only; credentials are never compiled in.
