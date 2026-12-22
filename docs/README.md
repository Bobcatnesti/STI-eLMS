# Documentation

Developer documentation for the STI eLMS multi-platform wrapper (`apkelms`).
The per-platform `README.md` files stay the source of truth for building and
installing each app; the documents here explain what the project is, how the
code is put together and how to keep it running.

## Map

| Document | What it answers |
| --- | --- |
| [OVERVIEW.md](OVERVIEW.md) | What this is: the problem, the product, the platforms, where data lives, the vocabulary. |
| [ARCHITECTURE.md](ARCHITECTURE.md) | How the wrappers are built: the shared three-layer design, data flow, offline store format, per-platform mapping. |
| [MAINTENANCE.md](MAINTENANCE.md) | How to maintain it: toolchains, CI and releases, tests, common tasks, troubleshooting. |
| [../android/DEVELOPMENT.md](../android/DEVELOPMENT.md) | Android code guide (Java, WebView, foreground service). |
| [../windows/DEVELOPMENT.md](../windows/DEVELOPMENT.md) | Windows code guide (.NET 8 WinForms, WebView2, MSI). |
| [../linux/DEVELOPMENT.md](../linux/DEVELOPMENT.md) | Linux code guide (C, GTK3, WebKitGTK 4.1). |
| [../ios/DEVELOPMENT.md](../ios/DEVELOPMENT.md) | iOS code guide (SwiftUI, WKWebView). |
| [../macos/DEVELOPMENT.md](../macos/DEVELOPMENT.md) | macOS code guide (SwiftUI, WKWebView). |
| [audit/README.md](audit/README.md) | Rolling audit: static and dynamic reports, findings, history. |

## Reading paths

- **New to the project:** [OVERVIEW.md](OVERVIEW.md), then
  [ARCHITECTURE.md](ARCHITECTURE.md), then the platform guide you will touch.
- **Preparing a release:** [MAINTENANCE.md](MAINTENANCE.md).
- **Debugging one platform:** `<platform>/DEVELOPMENT.md` plus the matching
  reports in `docs/audit/`.

## Conventions

- `<platform>/DEVELOPMENT.md` explains the code; `<platform>/README.md`
  explains how to build, run and install. Build commands are not duplicated
  here.
- Documents describe the code as committed. When code changes, update the
  matching document in the same change.
- Audit reports in `docs/audit/` are point-in-time records: do not rewrite
  them; start a new cycle entry instead.
