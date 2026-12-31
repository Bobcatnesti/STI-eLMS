# FIX

Open work. Status: planned, no code changed. Bugs found by code reading; none reproduced. Low-priority TODOs: `grep -rn TODO`.

## 1. Delete user data/cache on uninstall

Removes login session, offline store, settings, logs. Keeps files in Downloads.

| Platform | Now | Fix |
| --- | --- | --- |
| Android | OS removes app data (`allowBackup=false`) | none |
| iOS | OS removes app data | none |
| Windows | `%LOCALAPPDATA%\STI eLMS Cache` stays | `STIeLMS.wxs`: delete on uninstall only, not upgrade (`REMOVE="ALL" AND NOT UPGRADINGPRODUCTCODE`); reaches the uninstalling user only |
| Linux `.deb`/binary | `STIeLMSCache` dirs under `~/.local/share`, `~/.cache`, `~/.config` stay | package scripts must not touch home dirs: add menu "Delete all data" + `sti-elms --delete-data` |
| Linux Flatpak | data stays by default | document `flatpak uninstall --delete-data ph.sti.elmscache` |
| macOS | Application Support, UserDefaults, WebKit data stay | no uninstall hook: add menu "Delete all data and quit" |

## 2. Bugs

| Platform | Bug | Where | Fix |
| --- | --- | --- | --- |
| Android | Unchecking Documents can drop most queued extensionless pages | `SiteCrawler.pruneQueue` + `guessMime` | keep unknown-extension URLs queued; filter after fetch |
| Windows | Unchecking Enrolled can delete finished-course pages; unchecking Finished deletes nothing | `MainForm.CacheKeyFor` | classify by stored keep class |
| iOS | `applicationDidBecomeActive` likely never called (scene-based app) | `ReleaseUpdateChecker.swift` | observe `scenePhase` / `didBecomeActiveNotification` |

## 3. Improvement

Cached URLs are never re-downloaded, so pages go stale (seen on Android, iOS): refetch after an age limit.
