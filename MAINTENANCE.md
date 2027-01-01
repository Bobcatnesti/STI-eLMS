[← Back to README](README.md)

# Maintenance

Design: [ARCHITECTURE.md](ARCHITECTURE.md). Code: `<platform>/DEVELOPMENT.md`. Build: `<platform>/PLATFORM_GUIDE.md`. Repo layout and local test commands: [AGENTS.md](AGENTS.md).

## Toolchains

| Platform | Host | Needs |
| --- | --- | --- |
| Android | any | JDK 17+, Android SDK (`local.properties`), Gradle |
| Windows | Windows | .NET 8 SDK, WebView2 Runtime (WiX for MSI only) |
| Linux | Linux | gcc, make, GTK3, WebKitGTK 4.1, libsoup 3, libzstd dev |
| iOS/macOS | macOS | Xcode 15+, XcodeGen (`brew install xcodegen`) |

Dev machine is Windows: Apple builds only in CI (unsigned), so beyond compilation Apple findings are inspection-based. Linux compiles on Ubuntu box `wyse-muse`; GTK GUI only smoke-tested.

## CI and releases

`.github/workflows/build-release.yml`: on push to `main` with any non-Markdown change, PRs to `main` (build only), or `workflow_dispatch`; publishes a GitHub release when all build jobs succeed.

| Job | Runner | Output |
| --- | --- | --- |
| `android` | ubuntu-latest | debug + release universal APK (armeabi-v7a, arm64-v8a, x86, x86_64) |
| `windows` (x64, x86, arm64) | windows-latest / windows-11-arm | per-arch publish, MSI + setup EXE |
| `linux` (x64, arm64) | ubuntu-latest / ubuntu-24.04-arm | raw binary + `.deb` |
| `flatpak` (x86_64, aarch64) | ubuntu-latest / ubuntu-24.04-arm | `.flatpak` |
| `ios`, `macos` | macos-26-intel | iOS universal simulator ZIP + unsigned ARM64 IPA; universal DMG |
| `release` | ubuntu-latest | renames artifacts to `STIeLMS-<tag>-<asset>` (e.g. `windows-x64.msi`, `linux-arm64.deb`, `android-universal.apk`, `android-universal-debug.apk`, `macos.dmg`, `x86_64.flatpak`; raw `linux-x86_64`, `linux-arm64`), writes `SHA256SUMS`, publishes |

- ARM64 legs cost Actions minutes on private repos but yield real (not cross-compiled) ARM64 builds.
- Checks: Windows runs StoreCheck + MSI install/uninstall (both skipped on x86: runtime absent on x64 runner); Linux runs release-script tests (`packaging/release/test-*.sh`), `make check` (incl. Xvfb GUI smoke), verifies `.deb` arch; Android verifies four ABIs, runs store check (`run.ps1` works on Linux pwsh 7); Apple asserts both slices with `lipo`. Apple has no tests. Run CI-skipped checks locally.
- Tag: `v0.1.<run_number>` (`.<run_attempt>` on retries) from `RELEASE_TAG`.
- `workflow_dispatch` input `allow_partial_release` publishes despite failures, skipping missing artifacts: verify the run.
- Release body (generated): GitHub-generated notes since previous `v0.1.*` tag (fallback `git log`), download matrix (arch rows; Windows, Debian / Ubuntu, Flatpak, Android, iOS, macOS columns), platform notes. Edit matrix/notes in `packaging/release/generate-release-notes.sh`; its test runs in Linux x64 job. Changelog needs `fetch-depth: 0` in release checkout. Raw binaries built on Ubuntu; `.deb` targets Debian/Ubuntu family.

### Versioning

All set by CI; repo values are local defaults.

| Target | CI value | Local default |
| --- | --- | --- |
| Tag (`RELEASE_TAG`) | `v0.1.<run_number>[.<run_attempt>]` | - |
| MSI ProductVersion | `0.1.<run_number>`; must increase ("A newer version is already installed") | `-Version` 0.1.0 |
| Windows exe | tag minus `v` (`-AppVersion`) | 0.0.0 |
| Linux binary, `.deb`, Flatpak | tag minus `v` (`APP_VERSION`; manifest rewritten by `sed`) | `0.0.0-dev` |
| Android `versionCode` / `versionName` | `run_number*100+attempt` / tag minus `v` | 1 / `0.0.0-dev` |
| iOS/macOS | `MARKETING_VERSION` `0.1.<run_number>`, build = run number, `STI_ELMS_RELEASE_TAG` = tag | `project.yml` |

Manual MSI: `packaging/windows/build-msi.ps1 -Version <v> -Arch x64|x86|arm64`.

## Tests

| Target | Location | Coverage |
| --- | --- | --- |
| Android store | `android/tools/storecheck` (`run.ps1`) | real `OfflineStore.java` + stubs: zstd round trips, code-1 (gzip, zlib, raw deflate), dedupe, eviction, concurrency |
| Windows store | `windows/STIeLMSCache.Win/tests/StoreCheck` (`dotnet run -c Release`) | real `OfflineStore.cs` |
| Linux stress | `linux/tests/store_stress.c` | model-checked put/update/evict/reload/clear; use ASan/UBSan |
| Linux threads | `linux/tests/store_threads.c` | concurrent workers vs per-thread model |
| Linux GUI | `linux/tests/gui_smoke.sh` | Xvfb + private D-Bus, 10 s run |
| Linux all | `linux/Makefile` `make check` | stress seeds, gzip fallback, threads, GUI smoke |

## Common tasks

### Update compression dictionary

1. Replace `assets/elms-dict.zstd`.
2. Rebuild consumers (Android stages into APK, Linux installs it; see platform guides).
3. Existing encoding-2 entries may become unreadable: clear cache first, or keep the old dictionary until turnover. Apple unaffected.

### Regenerate icons

`scripts/make-icons.ps1` regenerates Android, Linux, iOS, Windows icons from `assets/sti-logo.png`; replace macOS PNGs manually.

### Add/rename cache category

Identical key everywhere. Touch:

- Android: `MainActivity.java` (`addCacheItem` labels), `SiteCrawler.java` classification.
- Windows: `MainForm.cs` system menu, `SiteCrawler.cs`.
- Linux: `settings.c/h`, `main.c` menu, `site_crawler.c`.
- Apple: `Settings.swift`, `SiteCrawler.swift`, identical in `ios/` and `macos/`.
- `ARCHITECTURE.md` settings table.

### Crawl limits/politeness

Pages, seen URLs, delay, workers, back-off live in each crawler. Keep defaults consistent; update docs.

### Sync the shared Apple sources

See the hard rule in [AGENTS.md](AGENTS.md#hard-rules); check all five shared files before commit:

```bash
git diff --no-index ios/STIeLMSCache/OfflineStore.swift macos/STIeLMSCache/OfflineStore.swift
```

### In-app host allowlist

STI/Microsoft domains can change. Update every platform's WebView client/delegate and crawler same-site filter; cookies only to `*.sti.edu`.

### Site change (markup/login)

1. Check login-redirect detection (crawl stop).
2. Check link extraction + content classification per crawler.
3. Re-crawl on Android/Windows; inspect debug log.
4. Store format changes must keep old TSV lines parseable (as with `encoding`).

### Cut release

Run local tests -> push `main` -> watch run, verify all artifacts -> install one per testable platform.

## Troubleshooting

| Symptom | Cause/fix |
| --- | --- |
| Logged out / crawl stops immediately | Another login kicked the session; log in, crawl resumes, cache kept |
| Unstyled offline page / no images (Linux, iOS, macOS) | Expected: no HTTPS interception; see platform guide |
| Windows shows WebView2 guide | Install WebView2 Runtime (Microsoft page), Retry |
| MSI refuses install | Newer ProductVersion installed: uninstall or bump `-Version` |
| Linux build fails | Missing dev packages, or GLib < 2.74 / WebKitGTK < 2.40 / libsoup < 3.4 |
| Apple build fails | Never compiled on Windows; fix in Xcode |
| APK won't install | Enable "install unknown apps" for the file manager/browser |
| Cache size < original files | Index records plain size; Android/Windows display compressed bytes, Linux/Apple account plain size |
| Release missing artifact | `allow_partial_release` run; check build job |

## Known limitations

One active eLMS session per account (all). Full lists: `<platform>/DEVELOPMENT.md` "Gotchas and known limitations".

| Platform | Open |
| --- | --- |
| Android | Low-severity crawler/store TODOs F-15..F-42; release APK debug-signed (real keystore before distribution) |
| Windows | Store lookups on UI thread during interception (F31); stale index lines until compaction; cache-limit dialog clamps hand-edited values to 100 MB; MSI needs .NET 8 Desktop Runtime + increasing version |
| Linux | No interception (best-effort offline; fallback is single HTML without assets); heuristic session detection; silent `CRAWL_MAX_SEEN` cap; GUI smoke-tested only |
| iOS/macOS | Unsigned CI-only builds, no tests; best-effort offline; no dictionary (encoding 2 unreadable); downloads buffered before size checks; hand-synced shared sources |

## Auditing

Optimization-first, two loops; reuse this method, don't resurrect old reports.

1. Static: structure, code, config, docs, deps -> duplication, complexity, inefficiency.
2. Dynamic: build/test; verify behavior, performance, compatibility, and that optimizations work.

Nothing is moved, deleted or claimed fixed without reference search + build/test run. Unexecuted checks are reported BLOCKED or NOT RUN, never passed.

### History

- Cycle 1 (baseline `f679862`): full static (Android, Windows, Apple, docs); dynamic checks Android (phone) 11/11 and Windows 11/11, no Critical static findings; Linux compiled on Ubuntu. Intermittent Linux store crash = heap-use-after-free in `offline_store_put` (eviction freed entry before index line written); fixed, ASan clean since.
- Cycles 2-3: re-audit after fixes (Android API 21 crash sites, Apple cookie scoping, Windows MSI prerequisite, Linux redirect cookie re-scoping) + delta audits.
- Optimize-audit loops 1-4 (Optimize -> Dynamic -> Static) per platform (results in platform guides): Windows/Android build-verified, Linux reviewed then rebuilt on Ubuntu, Apple inspection-only.
- No-browser hardening: guidance screens/link dialogs when WebView engine or external opener missing; never auto-installs.

### Verification state

| Area | Last result |
| --- | --- |
| Android | Build, lint, store check local; on-device cycle 1 (cold start 754-791 ms, 1,555 files / 248 MB cached, no crashes) |
| Windows | Release build, StoreCheck, MSI install/uninstall local + CI x64; ARM64 MSI install/uninstall CI (`windows-11-arm`); x86 MSI builds |
| Linux | `make`, `make check`, ASan/UBSan on `wyse-muse`; GUI smoke passes; CI `make check` x64 + ARM64 |
| iOS/macOS | CI builds simulator zip, ARM64 IPA, DMG; no tests/runtime checks |

## Docs upkeep

Update rules: [AGENTS.md](AGENTS.md#hard-rules). Keep `README.md` links and platform table correct.
