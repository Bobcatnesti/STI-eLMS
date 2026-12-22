# Structure audit - repository cleanup

Optimization-first audit of the whole repository layout, followed by a
second, execution-based audit of the result. Baseline commit `639d318`
(branch `main`); work done on `chore/repository-structure-cleanup`.

## Method

1. Static loop: inventory every tracked file, map each file to the
   application or subsystem that uses it, search for references before
   considering any move or removal, and judge the current layout before
   proposing a new one.
2. Dynamic loop: build and test every platform this host can run, then
   re-check path references in build files, packaging scripts and CI.

Nothing is moved or deleted unless a reference search and a build/test run
support it.

## Static audit

Inventory: 127 tracked files at the baseline. Top-level layout:

| Path | Purpose |
| --- | --- |
| `android/` | Gradle app, store check under `tools/storecheck` |
| `windows/` | .NET 8 WinForms app, store check under `tests/StoreCheck` |
| `linux/` | Makefile, C sources, desktop data, shell/C tests |
| `ios/`, `macos/` | XcodeGen apps, five shared Swift files |
| `packaging/` | `.deb`, Flatpak, WiX MSI and setup exe |
| `assets/` | STI logo and the trained `elms-dict.zstd` |
| `scripts/` | `make-icons.ps1` |
| `docs/` | overview, architecture, maintenance, audit records |
| `.github/` | `workflows/build-release.yml` |

Verdict: the existing arrangement already separates the five independent
native applications, packaging, shared assets, repository scripts,
documentation and CI. No directory rename, merge or new abstraction layer
would improve navigation, so **no files were moved and none were removed**.
Forcing a `platforms/` grouping or a shared Apple source directory would
break XcodeGen expectations or the deliberate per-platform duplication.

### Problems found and fixed

All were documentation drift; the tree itself was correct.

| ID | File | Problem | Fix |
| --- | --- | --- | --- |
| S-01 | `docs/README.md` | Conventions referenced `docs/platforms/*`, which does not exist | Point to `<platform>/DEVELOPMENT.md` |
| S-02 | `linux/DEVELOPMENT.md` | Claimed the `.github` directory was empty | Describe the real `linux` and `flatpak` CI jobs |
| S-03 | `ios/DEVELOPMENT.md` | Claimed no workflow files exist | Describe the real `ios` CI job |
| S-04 | `README.md` | Layout table documented only `docs/audit/`, not `docs/` | Show `docs/` and link `docs/README.md` |

### Reference audit

- Every relative Markdown link in all 21 tracked `.md` files resolves
  (checked automatically; anchors such as `MAINTENANCE.md#ci-and-releases`
  match existing headings).
- Build-time references all point at existing files: Gradle stages
  `../assets/elms-dict.zstd`; the Windows app and StoreCheck embed
  `..\..\assets\elms-dict.zstd`; the Makefile uses
  `$(realpath ../assets/elms-dict.zstd)`; `build-deb.sh`, the Flatpak
  manifest and `make install` read `assets/` and `linux/data/`; the WiX
  file reads `windows/STIeLMSCache.Win/app.ico` and `out/win-single`.
- Historical audit reports keep their point-in-time text by policy and
  were not rewritten.

### Retained despite apparent redundancy

| Path | Why it stays |
| --- | --- |
| `ios/STIeLMSCache/{DebugLog,NetworkMonitor,OfflineStore,Settings,SiteCrawler}.swift` and the `macos/` copies | Verified byte-identical (SHA-256). Each XcodeGen project compiles its own folder; there is no shared framework or symlink, and a symlink would make the Windows checkout unreliable. |
| `macos/.gitignore` | Overlaps the root ignore rules but follows the native project convention and covers `.DS_Store` locally. |
| `android/tools/storecheck/stubs/ph/sti/elmscache/DebugLog.java` | Minimal stub for the desktop-JVM check, not a copy of the app class. |
| `packaging/windows/Setup/` | A separate .NET project embedded into the setup exe, not app code. |
| `ios/.../AppIcon-1024.png` = `macos/.../icon_1024.png` | Same artwork in two separate asset catalogs; each platform needs its own copy. |
| `assets/elms-dict.zstd` | Trained binary artifact; every platform consumes it from this one location. |

## Dynamic audit

Executed on the cleanup branch after the documentation fixes (the fixes
touch no code, so the baseline results are the post-change results).

| Platform | Command | Result |
| --- | --- | --- |
| Android | `gradlew assembleDebug assembleRelease` | PASS - `BUILD SUCCESSFUL`, both APKs produced |
| Android store check | `android/tools/storecheck/run.ps1` | PASS - `ALL CHECKS PASSED` |
| Windows | `dotnet build windows/STIeLMSCache.Win -c Release` | PASS - 0 warnings, 0 errors |
| Windows store check | `dotnet run -c Release --project windows/STIeLMSCache.Win/tests/StoreCheck` | PASS - `ALL CHECKS PASSED` |
| Linux | `make -C linux` + `make check` | BLOCKED - no WSL distribution and no GTK/WebKitGTK development packages on this Windows host |
| iOS / macOS | `xcodegen generate` + `xcodebuild` | BLOCKED - no macOS, Xcode or XcodeGen on this host |

The Windows SDK is the user-local .NET 8 SDK at `%USERPROFILE%\.dotnet`;
the system `dotnet` has no SDK installed.

## Outcome

The repository was already well organized: this pass corrected stale
documentation rather than moving files. No structural regressions were
found in the dynamic loop, and the two unbuildable platforms are reported
as BLOCKED instead of claimed as verified.
