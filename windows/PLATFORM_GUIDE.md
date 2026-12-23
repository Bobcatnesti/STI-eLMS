# Windows app

.NET 8 WinForms shell around WebView2 (Edge) with a persistent Chromium profile.

- Project: `STIeLMSCache.Win/STIeLMSCache.Win.csproj`
- Requires the **WebView2 Runtime** (preinstalled on Windows 10/11) and the .NET 8 SDK.

## Build

```powershell
dotnet build windows\STIeLMSCache.Win -c Release
dotnet publish windows\STIeLMSCache.Win -c Release -r win-x64 --self-contained false
# other shipped architectures: -r win-x86 / -r win-arm64
```

Output: `windows/STIeLMSCache.Win/bin/Release/net8.0-windows/`.

## MSI installer

`packaging/windows/` holds the WiX authoring and a build script:

```powershell
.\packaging\windows\build-msi.ps1 -Version 0.1.42 -Arch x64
# -Version defaults to 0.1.0; -Arch is x64 (default), x86 or arm64
```

It publishes the single-file exe to `out/win-single/`, builds
`out/STIeLMS-<Version>[-<Arch>].msi` (per-machine install into the matching
Program Files folder, Start menu shortcut, Apps & features entry with the app
icon), copies the MSI to the fixed `out/setup-payload/STIeLMS.msi` path and
produces `out/STIeLMS-setup[-<Arch>].exe`, which embeds that MSI and forwards
its arguments to `msiexec` (e.g. `/quiet`). The x64 outputs keep the
unsuffixed historical names.

`-Version` becomes the MSI ProductVersion, so each release must use a higher
number (CI passes `0.1.<run_number>`): the MSI blocks downgrades with
"A newer version is already installed".

### Prerequisites

The MSI checks for the **.NET 8 Desktop Runtime** matching its architecture
(x64, x86 or ARM64) with a registry search (HKLM for machine-wide installs,
HKCU for per-user ones) and refuses
to install with a clear message when it is missing - the app is
framework-dependent (`--self-contained false`), not self-contained. The
**Microsoft Edge WebView2 Runtime** is also required, but it ships with
Windows 10/11. If it is really missing, the app shows a guide with a link to
Microsoft's official download page and a **Retry** button, so installing it
does not require an app restart. The app itself never runs an installer.

The setup exe itself is a .NET app too, so it needs the same desktop runtime
to start.

## Behavior

- There is no toolbar. All controls live in the window's **system menu**
  (`Alt+Space`): Refresh, cache the site, stop caching, cache-first mode,
  data saver, Auto-crawl, Wi-Fi only, "what to cache" per content type, cache
  limit, clear cache and the debug log. Check marks show the current state.
- Closing the window while a crawl is running hides it to a **tray icon**
  instead of quitting; the tray menu mirrors the system-menu commands plus
  Show window and Exit, and double-clicking the icon restores the window.
  When the crawl finishes while hidden, the app exits. Without a running
  crawl, closing quits.
- Status ("Caching: 12 cached, 40 queued", "Paused - waiting for Wi-Fi", ...)
  is shown in the **title bar**, not in a status bar.
- Cache + cookies live in `%LOCALAPPDATA%\STI eLMS Cache\WebView2` and survive
  restarts; the crawler's offline store lives in
  `%LOCALAPPDATA%\STI eLMS Cache\offline-cache` (TSV index + payload files,
  capped by the cache limit setting).
- The site crawler runs in the background with a few workers, a polite delay
  between requests, and backs off when the server rate-limits it. Completed
  courses can be excluded from caching.
- Offline fallback: when a navigation fails (a canceled navigation is not a
  failure), a panel reading "You're offline and this page isn't cached yet."
  with a **Retry** button is shown. Pages already cached can still be served
  from the offline store (always in cache-first mode, or whenever there is no
  network).
- External links open in the default browser. Only `http`, `https` and
  `mailto` links are allowed; anything else is ignored. When no app can open
  the link, a dialog shows the URL with **Copy link** and, for web links,
  **Open inside the app** - the in-app fallback is only used when the user
  picks it, never automatically.
- The window is suspended while minimized to save CPU and memory.
- Settings are stored in `%LOCALAPPDATA%\STI eLMS Cache\settings.conf`
  (same keys as the Android app).
- Debug logging is off by default; enable it from the system menu and view or
  save the log there. Turning it off clears the log.

## Known limitations

The cycle-2 Windows re-audit left these items open on purpose
(documented as known limitations, not fixed): W2-07, W2-08, W2-11,
W2-14, W2-15, W2-20 and W2-21.

## Audit notes

Recorded during the repository audits; they describe the audited commit, not
necessarily the current code.

Verified dynamically:

- Cycle-1 desktop checks: 11/11 passed - Release build, launch, CDP attach
  and navigation, crawl progress (48 -> 96 -> 143 cached in ~40 s, 1-2
  pages/s), system menu, no crashes in 15 minutes, MSI install and uninstall.
- `StoreCheck` (13 groups) passes; Release builds with 0 warnings after the
  unused WebView2 WPF assembly was dropped; MSI upgrade 0.1.42 -> 0.1.43 works
  and a downgrade is refused.

ARM64 is now built and MSI install/uninstall-tested on GitHub's
`windows-11-arm` runner. Not verified: the x86 MSI install (the x86 .NET
Desktop Runtime is not installed on the x64 runner).
