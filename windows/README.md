# Windows app

.NET 8 WinForms shell around WebView2 (Edge) with a persistent Chromium profile.

- Project: `STIeLMSCache.Win/STIeLMSCache.Win.csproj`
- Requires the **WebView2 Runtime** (preinstalled on Windows 10/11) and the .NET 8 SDK.

## Build

```powershell
dotnet build windows\STIeLMSCache.Win -c Release
dotnet publish windows\STIeLMSCache.Win -c Release -r win-x64 --self-contained false
```

Output: `windows/STIeLMSCache.Win/bin/Release/net8.0-windows/`.

## MSI installer

`packaging/windows/` holds the WiX authoring and a build script:

```powershell
.\packaging\windows\build-msi.ps1
```

It publishes the single-file exe to `out/win-single/` and produces
`out/STIeLMS-1.0.0.msi` (per-machine install into `C:\Program Files\STI eLMS`,
Start menu shortcut, Apps & features entry with the app icon).

## Behavior

- There is no toolbar. All controls live in the window's **system menu**
  (`Alt+Space`): cache the site, stop caching, cache-first mode, data saver,
  Wi-Fi only, "what to cache" per content type, cache limit, clear cache and
  the debug log. Check marks show the current state.
- Status ("Caching: 12 cached, 40 queued", "Paused - waiting for Wi-Fi", ...)
  is shown in the **title bar**, not in a status bar.
- Cache + cookies live in `%LOCALAPPDATA%\STI eLMS Cache\WebView2` and survive
  restarts; the crawler's offline store lives in
  `%LOCALAPPDATA%\STI eLMS Cache\offline-cache` (TSV index + payload files,
  capped by the cache limit setting).
- The site crawler runs in the background with a few workers, a polite delay
  between requests, and backs off when the server rate-limits it. Completed
  courses can be excluded from caching.
- Offline fallback: when a navigation fails, a panel with the reason and a
  **Retry** button is shown. Pages already cached can still be served from the
  offline store (always in cache-first mode, or whenever there is no network).
- External links open in the default browser. Only `http`, `https` and
  `mailto` links are allowed; anything else is ignored.
- The window is suspended while minimized to save CPU and memory.
- Settings are stored in `%LOCALAPPDATA%\STI eLMS Cache\settings.conf`
  (same keys as the Android app).
- Debug logging is off by default; enable it from the system menu and view or
  save the log there.
