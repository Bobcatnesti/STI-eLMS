[← Back to README](../README.md)

# Windows

.NET 8 WinForms + WebView2, persistent Chromium profile. Project: `STIeLMSCache.Win/STIeLMSCache.Win.csproj`. Needs .NET 8 SDK and WebView2 Runtime (preinstalled on Win 10/11). Internals: [DEVELOPMENT.md](DEVELOPMENT.md).

## Build

```powershell
dotnet build windows\STIeLMSCache.Win -c Release
dotnet publish windows\STIeLMSCache.Win -c Release -r win-x64 --self-contained false
# other shipped architectures: -r win-x86 / -r win-arm64
```

Output: `windows/STIeLMSCache.Win/bin/Release/net8.0-windows/`.

## MSI installer

```powershell
.\packaging\windows\build-msi.ps1 -Version 0.1.42 -Arch x64
# -Version defaults to 0.1.0; -Arch is x64 (default), x86 or arm64
```

Publishes single-file exe to `out/win-single/`; builds `out/STIeLMS-<Version>[-<Arch>].msi` (per-machine, Program Files, Start menu, Apps & features); copies to `out/setup-payload/STIeLMS.msi`; produces `out/STIeLMS-setup[-<Arch>].exe` (embeds MSI, forwards args to `msiexec`, e.g. `/quiet`). x64 names unsuffixed. `-Version` = ProductVersion, must increase (downgrades blocked: "A newer version is already installed"; CI: `0.1.<run_number>`).

Prerequisites: MSI requires .NET 8 Desktop Runtime for its arch (registry HKLM/HKCU), else refuses (app is framework-dependent); setup exe needs it too. WebView2 missing: app shows guide with Microsoft link + **Retry** (no restart; app never runs installers).

## Usage

- No toolbar: all controls in the system menu (`Alt+Space`): Refresh, cache site, stop, cache-first, data saver, Auto-crawl, Wi-Fi only, what to cache, cache limit (default 500 MB, 100 MB-8 GB), clear cache, debug log (view/save). Check marks show state.
- Close during crawl -> tray (same commands + Show window, Exit; double-click restores); exits when crawl finishes hidden. Otherwise close quits.
- Status shown in title bar (e.g. "Caching: 12 cached, 40 queued", "Paused - waiting for Wi-Fi"). Minimized window is suspended.
- Profile: `%LOCALAPPDATA%\STI eLMS Cache\WebView2`; store: `...\offline-cache`; settings: `...\settings.conf` (Android keys).
- Crawler: background, few workers, polite delay, rate-limit backoff; finished courses excludable.
- Failed navigation (not cancel): "You're offline and this page isn't cached yet." + **Retry**. Cached pages served in cache-first or offline.
- Tray balloon when a newer GitHub release exists (launch + every 12 h); click opens the release page; install manually.
- External links: default browser; only `http`/`https`/`mailto`; failure dialog with **Copy link** / **Open inside the app** (user-picked only).
- Debug logging off by default; disabling clears.

## Audit (audited commit, not necessarily current)

- Open by design: W2-07, W2-08, W2-11, W2-14, W2-15, W2-20, W2-21.
- Cycle 1: 11/11 (Release build, launch, CDP attach/navigation, crawl 48 -> 96 -> 143 in ~40 s, 1-2 pages/s, system menu, no crashes 15 min, MSI install/uninstall).
- `StoreCheck` (13 groups) passes; 0 build warnings after dropping unused WebView2 WPF assembly; MSI upgrade 0.1.42 -> 0.1.43 works, downgrade refused.
- ARM64 MSI install/uninstall tested in CI (`windows-11-arm`). Unverified: x86 MSI install (x86 runtime absent on x64 runner).
