# macOS

## Stack and source map

Swift 5.9, SwiftUI, AppKit and WKWebView; deployment target macOS 12; bundle ID ph.sti.elmscache. XcodeGen generates the project from project.yml.

Platform-specific files are STIeLMSCacheApp.swift, ContentView.swift, WebView.swift, ReleaseUpdateChecker.swift, DebugLogView.swift and Info.plist. The five shared files are listed in [iOS DEVELOPMENT.md](../ios/DEVELOPMENT.md) and must remain byte-identical across ios/ and macos/.

## Build and verify

On macOS:

    cd macos
    xcodegen generate
    open STIeLMSCache.xcodeproj

CI compiles an unsigned universal arm64/x86_64 app and packages STIeLMS.dmg. There is no test target. The app is not configured for Mac App Store sandboxing.

## Platform constraints

- WKWebView owns the persistent session. External links use NSWorkspace; downloads go to the user's Downloads folder.
- Desktop navigation controls provide Back, Forward, Home and Refresh; cache controls are in the floating menu.
- No app-level HTTPS resource interception. Offline fallback loads a cached main document and may omit subresources.
- Crawling runs while the app is active; there is no dedicated background crawler.
- Wi-Fi Cache only permits Wi-Fi and wired Ethernet paths; cellular and some tethered paths pause.
- Release checks run on launch, activation and every 12 hours while active. They notify but do not install.
- App Support data remains after the app bundle is moved to Trash. The offline store and WebView profile are not application-encrypted.

See [../ARCHITECTURE.md](../ARCHITECTURE.md) for the shared storage contract.
