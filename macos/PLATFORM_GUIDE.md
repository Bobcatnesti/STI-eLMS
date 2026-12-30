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

- External links: default browser.
- Back/Forward/Home/Refresh (top left; Cmd-[, Cmd-], Shift-Cmd-H, Cmd-R); floating menu top right without Refresh.
- Practically always 2 crawl workers.
- Icon: PNGs in `Assets.xcassets/AppIcon.appiconset`, hand-maintained (`scripts/make-icons.ps1` skips macOS).

## Verification (never run on a Mac; CI builds universal DMG)

Run the iOS test plan, plus Back/Forward/Home/Refresh, Share (`NSSharingServicePicker`), Save (`NSSavePanel`).

Open items: DEVELOPMENT.md and [iOS gotchas](../ios/DEVELOPMENT.md#9-gotchas-and-known-limitations).
