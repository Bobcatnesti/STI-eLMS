[← Back to README](../README.md)

# macOS

SwiftUI + WKWebView sibling of iOS. Target macOS 12, bundle `ph.sti.elmscache`. Needs macOS, Xcode 15+, XcodeGen; not buildable on Windows. Internals: [DEVELOPMENT.md](DEVELOPMENT.md). Shared sources, defaults, offline behavior: see [iOS guide](../ios/PLATFORM_GUIDE.md).

## Build

```bash
cd macos
xcodegen generate
open STIeLMSCache.xcodeproj
```

Set signing team, build and run. CI DMG is unsigned: right-click -> Open first time.

## Differences from iOS

- External links: default browser (unopenable: Copy Link / open inside for web).
- Features (as iOS): persistent session, `_blank` in same view; Cache site/Stop, Cache-first, Data saver, Wi-Fi Cache only, Auto-crawl dashboard (off by default), What to cache (16; all on except Finished course), Cache limit 100 MB-8 GB, Clear cache, Debug logging + log sheet (Share/Save).
- Update notification when a newer GitHub release exists (launch, app activation, every 12 h); download manually.
- Back/Forward/Home/Refresh (top left; Cmd-[, Cmd-], Shift-Cmd-H, Cmd-R); floating menu top right without Refresh.
- Practically always 2 crawl workers.
- Icon: PNGs in `Assets.xcassets/AppIcon.appiconset`, hand-maintained (`scripts/make-icons.ps1` skips macOS).

## Verification (never run on a Mac; CI builds universal DMG)

Run the iOS test plan, plus Back/Forward/Home/Refresh, Share (`NSSharingServicePicker`), Save (`NSSavePanel`).

Open items: DEVELOPMENT.md and [iOS gotchas](../ios/DEVELOPMENT.md#9-gotchas-and-known-limitations).
