# iOS app

SwiftUI + WKWebView wrapper. **Cannot be built on Windows** - this needs macOS with
Xcode 15+ (and XcodeGen, `brew install xcodegen`, to generate the project).

## Generate and build

```bash
cd ios
xcodegen generate
open STIeLMSCache.xcodeproj
```

Then run on a simulator or device from Xcode (set your signing team first).

## Behavior

- Persistent `WKWebsiteDataStore.default()`: cookies and local storage survive restarts.
- 512 MB shared `URLCache` for the HTTP cache.
- Entra ID redirects stay in the app; other hosts open in Safari.
- `target="_blank"` links are loaded in the same web view so the session stays in
  one cookie jar.

## Notes

- Deployment target: iOS 15.
- Bundle id: `ph.sti.elmscache`.
