# Audit overview

Rolling audit of the STI eLMS multi-platform wrapper, following the
optimization-first + two-loop (static / dynamic) methodology.

## Baseline

- Repository: `apkelms` (GitHub `Bobcatnesti/STI-Cache`), branch `main`.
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
| 1a | Static: Android, Windows, Apple code, docs | complete for Android/Windows/Apple/docs; Linux deferred |
| 1b | Dynamic: Android, Windows | complete (all green); Linux GUI pending |
| 1c | Fixes from 1a/1b | in progress (platform agents) |
| 2 | Repeat both loops after fixes | pending |

## Documents

- `STATIC_AUDIT.md` - findings from code inspection.
- `DYNAMIC_AUDIT.md` - executed builds/tests with actual results.
- `FINDINGS.md` - consolidated, cross-validated issue tracker.
- `OPTIMIZATION_REPORT.md` - optimization opportunities and changes.
- `AUDIT_HISTORY.md` - previous cycles and resolved issues.

## Verification constraints (honesty rules)

- eLMS allows only ONE active session per account: logging in from
  another browser kicks this app's session. The crawler detects the
  login redirect, stops, and keeps the cache; a later crawl resumes.
- Linux binaries are compiled on an Ubuntu box over ssh; the GTK GUI
  can only be smoke-tested there.
- Apple targets cannot be built on this Windows machine - all Apple
  findings are inspection-based until a Mac is available.
- Anything not actually executed is marked BLOCKED or NOT RUN.
