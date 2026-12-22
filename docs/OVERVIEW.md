# Overview: what this is

**STI eLMS** (`apkelms`) is a multi-platform wrapper for
<https://elms.sti.edu/>, the STI e-learning site. It is a native browser
window locked to that site, plus a cache that keeps the site usable on a slow
or absent connection. It is an independent client, not an official STI
product.

## The problem

- `elms.sti.edu` runs NeoLMS behind Microsoft Entra ID SSO.
- The site has no service worker of its own, so nothing beyond the browser's
  ordinary HTTP cache is available offline.
- The same pages - course content, files, messages, notifications - are
  visited again and again, often on metered mobile data or a weak signal.

## The approach

Each platform is a native WebView shell that does three things:

1. **Keeps the session.** A persistent WebView profile plus cookie jar means
   the student logs in once (including the Entra ID redirect flow) and stays
   logged in between launches.
2. **Caches deliberately.** An offline crawler walks the site with the same
   session, in a priority order, and stores pages and assets in the app's own
   offline store with per-type toggles, storage sizes and a size limit.
3. **Serves what it stored.** Cached content is served when offline or in
   `cache-first` mode; `data saver` blocks images.

The site's own HTTP cache is still used, but the offline store is what makes
the behavior controllable (categories, sizes, eviction).

## Features

Shared by all wrappers:

- Persistent session through the Microsoft Entra ID redirect.
- Network-first browsing with cached fallback when offline.
- Offline crawler with a priority order (course content, messages,
  notifications, to-do, calendar, files, finished courses, rest), per-type
  toggles, per-category storage sizes and a configurable limit.
- Text payloads compressed at rest (zstd with a trained eLMS dictionary where
  the platform provides it, zlib on Apple), content-hash dedupe, 30-day TTL
  entries evicted first, per-account cache demotion.
- External links open in the system browser; eLMS and Microsoft login hosts
  stay in the app. Links nothing can open show a copy/open dialog instead of
  being swallowed.
- Crawls require a login, stop on logout or session expiry, and can pause on
  Wi-Fi-only mode.
- Debug logging, viewable and savable from the app.

## Platform matrix

| Platform | Folder | Stack | UI for controls | Background crawl |
| --- | --- | --- | --- | --- |
| Android (primary) | `android/` | Java, Android WebView, Gradle, minSdk 21 | Floating draggable menu button | Foreground service |
| Windows | `windows/` | .NET 8 WinForms + WebView2 | Window system menu (`Alt+Space`) | Tray icon |
| Linux | `linux/` | C, GTK3 + WebKitGTK 4.1 | Toolbar + menu | Worker threads |
| iOS | `ios/` | Swift/SwiftUI, WKWebView, XcodeGen | Floating menu | Foreground only |
| macOS | `macos/` | Swift/SwiftUI, WKWebView, XcodeGen | Toolbar + floating menu | Foreground only |

Offline serving is fully transparent only on Android and Windows (their
WebViews allow request interception). Linux and the Apple apps can show a
cached page best-effort. See [ARCHITECTURE.md](ARCHITECTURE.md) for why.

## What it is not

- Not a general-purpose browser: it is bound to the eLMS and Microsoft login
  hosts.
- Not a VPN or proxy: the crawler uses the student's own logged-in session.
- Not a credential store: passwords are typed into the site's own login flow.
  The repo's `.env` file is for manual testing only and is git-ignored;
  credentials are never compiled into any app.

## Where the data lives

| Platform | Web profile (cookies, HTTP cache) | Offline store | Settings |
| --- | --- | --- | --- |
| Android | WebView app storage | `filesDir/offline-cache` | SharedPreferences |
| Windows | `%LOCALAPPDATA%\STI eLMS Cache\WebView2` | `%LOCALAPPDATA%\STI eLMS Cache\offline-cache` | `%LOCALAPPDATA%\STI eLMS Cache\settings.conf` |
| Linux | `~/.local/share/STIeLMSCache` + `~/.cache/STIeLMSCache` | `~/.local/share/STIeLMSCache/offline-cache` | `~/.local/share/STIeLMSCache/settings.conf` |
| iOS / macOS | WKWebsiteDataStore default | `Application Support/STIeLMSCache/offline-cache` | UserDefaults |

XDG variables are honored on Linux. Uninstalling or clearing app data removes
all of it; nothing is sent anywhere else.

## Releases

Every push to `main` is built by `.github/workflows/build-release.yml` and
published as tag `v0.1.<run_number>` with Android APKs, Windows EXE/MSI/ZIP
(x64 and ARM64), Linux `.deb`, Flatpak and raw binary, iOS simulator zip and
unsigned IPA, and a universal macOS DMG. See
[MAINTENANCE.md](MAINTENANCE.md#ci-and-releases) for details.

## Glossary

- **eLMS** - the STI learning site at `elms.sti.edu` (NeoLMS).
- **wrapper** - an app that hosts one site in a native WebView.
- **WebView** - the platform's embedded browser engine (Android WebView,
  WebView2, WebKitGTK, WKWebView).
- **Entra ID** - Microsoft's identity service the site redirects to for login.
- **crawler** - the in-app worker that walks the site with the session and
  fills the offline store.
- **offline store** - the app-owned cache: a TSV index plus payload files.
- **keep class** - an entry's eviction priority (enrolled courses are kept
  longest, finished courses are dropped first).
- **TTL** - entries older than 30 days are evicted first; nothing is deleted
  on a timer.
- **cache-first** - prefer cached content over the network.
- **data saver** - block images while browsing.
- **dictionary** - `assets/elms-dict.zstd`, a zstd dictionary trained on eLMS
  text to compress pages better.
