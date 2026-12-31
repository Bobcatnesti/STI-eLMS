# Windows

## Stack and source map

.NET 8 WinForms app with WebView2; target framework net8.0-windows. The app is framework-dependent and publishes as a single-file executable.

| Source | Responsibility |
| --- | --- |
| MainForm.cs | WebView2 lifecycle, system menu/tray, navigation, GET interception and crawl orchestration |
| SiteCrawler.cs | Priority queue, manual redirects, cookie scoping, fetch and classification |
| OfflineStore.cs | TSV index, content-addressed payloads, zstd compression and eviction |
| AppSettings.cs | settings.conf persistence |
| ReleaseUpdateChecker.cs | GitHub latest-release polling |
| Program.cs | single-instance mutex and exception handling |
| tests/StoreCheck | standalone checks against the real store/settings/log sources |

The project file pins WebView2 and ZstdSharp dependencies and embeds assets/elms-dict.zstd.

## Build and verify

    dotnet build windows/STIeLMSCache.Win -c Release
    dotnet run --project windows/STIeLMSCache.Win/tests/StoreCheck -c Release

MSI build (requires WiX 5):

    ./packaging/windows/build-msi.ps1 -Version 0.1.42 -Arch x64

Use x86 or arm64 for other packages. ProductVersion must increase for MSI upgrades. CI builds all three architectures; install/uninstall smoke tests run on x64 and ARM64. The x86 runner lacks the matching .NET Desktop Runtime for that test.

## Runtime constraints

- WebView2 owns the persistent profile. The app requires the matching .NET 8 Desktop Runtime and WebView2 Runtime.
- GET resource interception can serve the app store in cache-first/offline mode. Interception currently runs from the WebView2 UI event path; keep expensive store work off that path.
- Alt+Space opens the system menu. Closing during a crawl hides the window to the notification area; the app exits when the crawl finishes.
- Crawl uses one or two workers, a 750 ms request delay, manual redirects and a 30-second 429/503 backoff. Session cookies are scoped to HTTPS STI hosts at each redirect.
- Update checks run at launch and every 12 hours while the app runs; they notify but do not install.
- Profile, settings and offline cache are under %LOCALAPPDATA%/STI eLMS Cache. Removing the MSI does not remove per-user data.
- Cache entries and WebView profile data are not protected by application-level encryption.

See [../ARCHITECTURE.md](../ARCHITECTURE.md) for the store format and [../MAINTENANCE.md](../MAINTENANCE.md) for shared invariants.
