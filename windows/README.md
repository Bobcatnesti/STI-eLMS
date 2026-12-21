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

## Behavior

- Cache + cookies live in `%LOCALAPPDATA%\STI eLMS Cache\WebView2` and survive restarts.
- External links open in the default browser.
- Back / Refresh toolbar, offline fallback panel with Retry.
