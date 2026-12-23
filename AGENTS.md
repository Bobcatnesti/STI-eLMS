# AGENTS.md

## What this repo is

One product, five native implementations: `android/` (Java, primary platform),
`windows/` (C#/.NET 8 WinForms + WebView2), `linux/` (C, GTK3 + WebKitGTK 4.1),
`ios/` and `macos/` (SwiftUI + WKWebView). There is no shared runtime - the same
behavior is re-implemented per platform and kept in sync by hand, so most
behavior changes touch all five plus the docs.

Read before editing: `ARCHITECTURE.md` (shared design, store format, settings
keys), `MAINTENANCE.md` (toolchains, tests, CI, release process), and the
platform's own `PLATFORM_GUIDE.md` (build/install) and `DEVELOPMENT.md`
(file-by-file code guide).

## Hard rules

- **One eLMS session per account.** Never run two logins/crawls/browser
  operations at once (including in parallel subagents) - eLMS kicks the other
  session out.
- **`ios/` and `macos/` share five Swift files byte-for-byte identical**:
  `DebugLog`, `NetworkMonitor`, `OfflineStore`, `Settings`, `SiteCrawler`.
  Edit one copy, copy it over, and verify with
  `git diff --no-index ios/STIeLMSCache/X.swift macos/STIeLMSCache/X.swift`
  (empty = identical).
- **The offline index TSV is a cross-platform wire format**:
  `url \t file \t mime \t time \t size [\t keepClass [\t encoding]]`. The
  encoding column is optional and old six-column lines must stay readable;
  `size` is the plain (uncompressed) byte count on every platform. Check every
  platform's store (and the docs) before changing a reader or writer.
- **Settings keys are identical on every platform** (`ARCHITECTURE.md` table).
  Adding/renaming a cache category touches all five platforms, the docs table,
  and the per-platform menus.
- **Pushing to `main` is releasing.** Every non-Markdown push runs
  `.github/workflows/build-release.yml`, builds all platforms and publishes
  release `v0.1.<run_number>`. Docs-only pushes are skipped (`paths-ignore:
  '**.md'`).
- `auto_crawl` defaults to **off** on every platform; keep it that way.
- `.env` (repo root) holds the local test account. It is git-ignored - never
  print, edit or commit it, and never compile credentials into an app.
- Keep docs with the code: platform code changes -> that platform's
  `DEVELOPMENT.md`; build/usage changes -> `PLATFORM_GUIDE.md`; shared
  settings/format/limits -> `ARCHITECTURE.md` and `MAINTENANCE.md`.
- **Subagents: prefer a new subagent with no context over continuing an
  existing one** - write the full task and context into its prompt.

## Build and test

| Platform | Build | Tests |
| --- | --- | --- |
| Android | `cd android` then `.\gradlew assembleDebug` (JDK 17+, Android SDK via `local.properties`) | `powershell -ExecutionPolicy Bypass -File .\tools\storecheck\run.ps1` (desktop JVM, real `OfflineStore.java` + stubs) |
| Windows | `dotnet build windows/STIeLMSCache.Win -c Release` | `dotnet run --project windows/STIeLMSCache.Win/tests/StoreCheck -c Release` (links the real store/settings sources) |
| Linux | `cd linux` then `make` | `make check` (stress seeds, gzip fallback, threads, Xvfb GUI smoke) |
| iOS / macOS | `cd ios` or `macos`, `xcodegen generate`, build in Xcode | none checked in |

- Linux needs GTK3, WebKitGTK 4.1, libsoup 3 and libzstd dev files; Apple needs
  macOS + Xcode 15+ + XcodeGen. Neither can be built on a plain Windows box -
  use a Linux host / macOS runner.
- Run locally what CI covers before pushing: Windows StoreCheck, Linux
  `make check`, Android store check. Apple has no tests - CI `xcodebuild` is
  the only compile check, so Swift changes are validated only after pushing.
- Version numbers mostly come from the CI run number (release tag
  `v0.1.<run_number>`, MSI `0.1.<run_number>`, `.deb` `1.0.<run_number>`).
  Android is the exception: its version lives in
  `android/app/build.gradle.kts`.

## Layout notes

- `packaging/` - installer build scripts (`.deb`, MSI/setup, Flatpak);
  `scripts/` - helper scripts (`make-icons.ps1`); `assets/` - logo and the
  trained `elms-dict.zstd` compression dictionary.
- Generated output (`out/`, `bin/`, `obj/`, Gradle build dirs, XcodeGen
  projects) is never edited or committed.
- The Android APK in CI is universal (four ABIs); the release APK is signed
  with the debug key on purpose for testing.
