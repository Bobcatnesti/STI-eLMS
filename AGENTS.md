# Repository instructions

## Source of truth

Code and build configuration define behavior. Treat documentation as a compact index of contracts and non-obvious constraints; verify implementation before changing it. Do not copy an old doc claim forward without checking its source.

Read [ARCHITECTURE.md](ARCHITECTURE.md) for shared contracts, [MAINTENANCE.md](MAINTENANCE.md) for CI/checks, and the relevant platform DEVELOPMENT.md before editing.

## Invariants

- The five ports are independent implementations. Keep shared behavior and setting names aligned.
- Only one active STI eLMS session per account is reliable; the site may invalidate another login. Do not run concurrent authenticated browser/crawler sessions.
- Crawl only HTTPS STI hosts. Re-scope session cookies on every redirect; never forward them to an external host.
- The offline index is a cross-platform format: URL, payload filename, MIME type, timestamp, uncompressed size, optional keep class, optional encoding. Preserve legacy five/six-column readers when extending it.
- The five files DebugLog.swift, NetworkMonitor.swift, OfflineStore.swift, Settings.swift and SiteCrawler.swift must remain byte-identical between ios/ and macos/. Edit one, copy it to the sibling, then compare.
- Keep the 16 cache setting keys aligned across all ports. A new category affects crawler classification, retention, UI, tests and docs.
- auto_crawl defaults off. Do not change the default without an explicit product decision.
- The account-switch path currently demotes old cache entries; it does not isolate or encrypt them. Never describe demotion as secure deletion or account isolation.
- The offline store has no application-level encryption. The WebView profile is separate and must be assessed independently.
- Never print, edit, commit or compile credentials from the root .env. Use only a local manual-test account.
- Never commit generated output: Gradle build/, XcodeGen projects/build/, bin/, obj/, out/ or test scratch files.

## Checks

| Platform | Build | Automated check |
| --- | --- | --- |
| Android | cd android && ./gradlew assembleDebug assembleRelease | pwsh -File android/tools/storecheck/run.ps1 |
| Windows | dotnet build windows/STIeLMSCache.Win -c Release | dotnet run --project windows/STIeLMSCache.Win/tests/StoreCheck -c Release |
| Linux | make -C linux | make -C linux check |
| iOS / macOS | XcodeGen + xcodebuild on macOS | CI compile only; no test targets |

CI is the final compile check for Apple. Do not report an unrun build, test or device check as passed.

## Workflow

A push to main that changes non-Markdown files runs the release workflow. A successful main build publishes a release; pull requests build without publishing. Markdown-only pushes are skipped by the push trigger. Review the workflow before changing those rules.
