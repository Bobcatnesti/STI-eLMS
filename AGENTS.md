[← Back to README](README.md)

# AGENTS.md

One product, five native ports: `android/` (Java, primary), `windows/` (C#/.NET 8 WinForms + WebView2), `linux/` (C, GTK3 + WebKitGTK 4.1), `ios/`, `macos/` (SwiftUI + WKWebView). No shared runtime; parity is manual, so most behavior changes touch all five + docs.

Read before editing: `ARCHITECTURE.md` (design, store format, settings keys), `MAINTENANCE.md` (toolchains, tests, CI, release), platform `PLATFORM_GUIDE.md` (build/install) + `DEVELOPMENT.md` (code map; shared Apple files: `ios/DEVELOPMENT.md`).

## Hard rules

- One eLMS session per account: never run concurrent logins/crawls/browser ops (including parallel subagents); eLMS kicks the other session.
- `DebugLog`, `NetworkMonitor`, `OfflineStore`, `Settings`, `SiteCrawler` `.swift` are byte-identical in `ios/` and `macos/`: edit one, copy, verify empty `git diff --no-index ios/STIeLMSCache/X.swift macos/STIeLMSCache/X.swift`.
- Offline index TSV is a cross-platform wire format: `url \t file \t mime \t time \t size [\t keepClass [\t encoding]]`. `encoding` optional; old six-column lines must parse; `size` = uncompressed bytes. Check every platform's store and docs before changing a reader/writer.
- Settings keys identical on all platforms (`ARCHITECTURE.md` table). Adding/renaming a cache category touches all five, the docs table and per-platform menus.
- Push to `main` = release: any non-Markdown push runs `.github/workflows/build-release.yml` and publishes `v0.1.<run_number>`. Docs-only skipped (`paths-ignore: '**.md'`).
- `auto_crawl` defaults off on every platform; keep it.
- `.env` (root, git-ignored) holds the local test account: never print, edit, commit or compile into an app.
- Docs follow code: platform code -> its `DEVELOPMENT.md` (shared Apple files -> `ios/DEVELOPMENT.md`); build/usage/user-facing behavior -> `PLATFORM_GUIDE.md`; shared settings/format/limits/release steps -> `ARCHITECTURE.md` + `MAINTENANCE.md`.
- Subagents: prefer a fresh one (full task + context in prompt) over continuing one.

## Build and test

| Platform | Build | Tests |
| --- | --- | --- |
| Android | `cd android`; `.\gradlew assembleDebug` (JDK 17+, SDK via `local.properties`) | `powershell -ExecutionPolicy Bypass -File .\tools\storecheck\run.ps1` (desktop JVM, real `OfflineStore.java` + stubs) |
| Windows | `dotnet build windows/STIeLMSCache.Win -c Release` | `dotnet run --project windows/STIeLMSCache.Win/tests/StoreCheck -c Release` (links real store/settings sources) |
| Linux | `cd linux && make` | `make check` (stress seeds, gzip fallback, threads, Xvfb GUI smoke) |
| iOS/macOS | `cd ios|macos`, `xcodegen generate`, Xcode | none |

- Linux needs GTK3, WebKitGTK 4.1, libsoup 3, libzstd dev; Apple needs macOS, Xcode 15+, XcodeGen. Neither builds on plain Windows: use Linux host / macOS runner.
- Before push run CI-covered checks: Windows StoreCheck, `make check`, Android store check. Apple: CI `xcodebuild` is the only compile check, so Swift is validated only after push.
- CI injects every version from the run number (`v0.1.<run_number>`; details: `MAINTENANCE.md`); in-repo values are local defaults. Update checkers compare against them.

## Layout

- `packaging/`: `.deb`, MSI/setup, Flatpak scripts. `scripts/`: helpers (`make-icons.ps1`). `assets/`: logo, trained `elms-dict.zstd`.
- Never edit/commit generated output (`out/`, `bin/`, `obj/`, Gradle build dirs, XcodeGen projects).
- CI Android APK is universal (four ABIs); release APK is intentionally debug-key signed for testing.
