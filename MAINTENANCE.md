# Maintenance

## Toolchains

| Platform | Requirements |
| --- | --- |
| Android | JDK 17+ (CI: Temurin 21), Android SDK, checked-in Gradle wrapper |
| Windows | Windows, .NET 8 SDK, WebView2 Runtime; WiX 5 for MSI |
| Linux / Flatpak | Linux, GCC, make, GTK3, WebKitGTK 4.1, libsoup 3, libzstd |
| iOS / macOS | macOS, Xcode 15+, XcodeGen |

Linux build minimums are GLib 2.74, WebKitGTK 4.1 2.40 and libsoup 3.4. The libsoup requirement is security-relevant: redirect handling must re-scope cookies.

## Build and test

| Platform | Command |
| --- | --- |
| Android build | cd android && ./gradlew assembleDebug assembleRelease |
| Android store check | pwsh -File android/tools/storecheck/run.ps1 |
| Windows build | dotnet build windows/STIeLMSCache.Win -c Release |
| Windows store check | dotnet run --project windows/STIeLMSCache.Win/tests/StoreCheck -c Release |
| Linux build + checks | make -C linux check |
| Apple | xcodegen generate, then xcodebuild in ios/ or macos/ |

Android and Windows have standalone store checks; Linux make check runs store stress, concurrency and GUI smoke tests. Apple has no test targets; CI compiles unsigned artifacts only.

## CI and releases

Workflow: .github/workflows/build-release.yml.

- Pull requests to main build all platform artifacts; they do not publish a release.
- A non-Markdown push to main builds Android, Windows (x64/x86/ARM64), Linux DEB (x86-64/ARM64), Flatpak (x86-64/ARM64), iOS and macOS. Successful jobs allow the release job to publish.
- Markdown-only pushes are ignored by the push trigger. Pull requests still run the workflow.
- Tag format: v0.1.<run_number>; retries append .<run_attempt>. Windows MSI ProductVersion uses 0.1.<run_number>.
- A manual workflow_dispatch run may enable allow_partial_release. Verify missing artifacts before distributing a partial release.
- Release asset naming and the download matrix are maintained by packaging/release/generate-release-notes.sh. The generated matrix distinguishes Windows, Debian, Flatpak, Android, iOS and macOS.

The release APK is debug-key signed for direct testing, not Play distribution. Windows installers are framework-dependent and require the matching .NET 8 Desktop Runtime. Apple artifacts are unsigned.

## Cross-platform changes

- Cache category: update each port's settings model, crawler classification, retention class, UI, tests and this architecture's settings contract.
- Store format: preserve existing TSV columns and encoding readers; add compatibility tests on every port.
- Auth/navigation: update the WebView allowlist separately from the narrower crawler host filter. Re-check cookie scoping on every redirect.
- Shared Apple implementation: keep DebugLog.swift, NetworkMonitor.swift, OfflineStore.swift, Settings.swift and SiteCrawler.swift identical in ios/ and macos/.
- Dictionary: assets/elms-dict.zstd is embedded/staged by platform builds. A dictionary replacement can make existing encoding-2 cache entries unreadable; test migration or require cache reset explicitly.
- Update behavior, cache semantics and platform limitations in the relevant DEVELOPMENT.md only when code changes.

## Operational constraints

- One active authenticated session per account is reliable; a second login may invalidate the first.
- Linux and Apple offline support is best-effort, not transparent HTTPS interception.
- Account switching currently demotes previous entries; it does not securely erase or isolate them.
- Never claim a check passed unless its command or CI job actually ran. See [AGENTS.md](AGENTS.md) for commands.
