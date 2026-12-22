# Audit overview

Rolling audit of the STI eLMS multi-platform wrapper, following the
optimization-first + two-loop (static / dynamic) methodology.

## Baseline

- Repository: `apkelms` (GitHub `Bobcatnesti/STI-eLMS`), branch `main`.
- Baseline commit: `f679862` (iOS and macOS full port).
- Platforms: Android (`android/`), Windows (`windows/`),
  Linux (`linux/`), iOS (`ios/`), macOS (`macos/`).
- Build systems: Gradle (Android), .NET 8 + WebView2 (Windows),
  Make + GTK3/WebKitGTK (Linux), XcodeGen + Xcode (Apple).
- CI: `.github/workflows/build-release.yml` builds every platform
  and publishes a release on each push to `main`.

## Audit cycles

| Cycle | Scope | Status |
| --- | --- | --- |
| 1a | Static: Android, Windows, Apple code, docs | complete |
| 1b | Dynamic: Android, Windows, Linux GUI | complete (all green) |
| 1c | Fixes from 1a/1b | complete (Windows 28, Android 29, Apple 21, Linux store UAF) |
| 2a | Static: Android, Apple, Windows, Linux + docs | complete (Android R-01..R-13; Apple A2-xx; Windows W2-xx; Linux L2-xx) |
| 2b | Dynamic: Android lint/build | complete (0 NewApi errors) |
| 2c | Fixes from cycle 2 | in progress (platform agents) |

## Documents

- `STATIC_AUDIT.md` - findings from code inspection.
- `DYNAMIC_AUDIT.md` - executed builds/tests with actual results.
- `FINDINGS.md` - consolidated, cross-validated issue tracker.
- `OPTIMIZATION_REPORT.md` - optimization opportunities and changes.
- `AUDIT_HISTORY.md` - previous cycles and resolved issues.
- `STRUCTURE_AUDIT.md` - repository layout cleanup: static reference
  audit plus the builds/tests that verified it.

## Verification constraints (honesty rules)

- eLMS allows only ONE active session per account: logging in from
  another browser kicks this app's session. The crawler detects the
  login redirect, stops, and keeps the cache; a later crawl resumes.
- Linux binaries are compiled on an Ubuntu box over ssh; the GTK GUI
  can only be smoke-tested there.
- Apple targets cannot be built on this Windows machine - all Apple
  findings are inspection-based until a Mac is available.
- Anything not actually executed is marked BLOCKED or NOT RUN.
