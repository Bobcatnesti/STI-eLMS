# FIX

Open work. Status: planned, no code changed. Bugs found by code reading; none reproduced. Low-priority TODOs: `grep -rn TODO`.

## 1. Clear cache on uninstall

Automatic; deletes what menu "Clear cache" deletes (offline store + web HTTP cache). Keeps login, settings, Downloads. Never on upgrade.

| Platform | Plan |
| --- | --- |
| Android, iOS | none: OS removes app data |
| Windows MSI | new `STIeLMS.exe --clear-cache` (handled in `Program.cs` before single-instance check): remove `offline-cache` + `WebView2\EBWebView\Default\Cache` under `%LOCALAPPDATA%\STI eLMS Cache`. `STIeLMS.wxs`: run it before `RemoveFiles`, impersonated, errors ignored, if `REMOVE="ALL" AND NOT UPGRADINGPRODUCTCODE`. Uninstalling user only |
| Linux `.deb` | `build-deb.sh` adds `postrm`: on `remove` only, per `getent passwd` user, `runuser` (never delete as root) `rm -rf` `~/.local/share/STIeLMSCache/{offline-cache,offline-render}` + `~/.cache/STIeLMSCache`. Misses custom XDG paths; Debian discourages touching home dirs |
| macOS | not possible: drag-to-Trash runs no code |
| Flatpak | no hook: `flatpak uninstall --delete-data ph.sti.elmscache` (also deletes login) |
| Windows ZIP, raw Linux binary | no uninstaller |

Steps:

1. Windows flag + MSI action; CI smoke test: seed files, uninstall, assert cache gone, `settings.conf` kept.
2. Linux `postrm`; CI: install `.deb`, seed, remove, assert the same.
3. Update platform docs.
4. PR (CI builds, no release) -> merge (publishes release).

## 2. Bugs

| Platform | Bug | Where | Fix |
| --- | --- | --- | --- |
| Android | Unchecking Documents can drop most queued extensionless pages | `SiteCrawler.pruneQueue` + `guessMime` | keep unknown-extension URLs queued; filter after fetch |
| Windows | Unchecking Enrolled can delete finished-course pages; unchecking Finished deletes nothing | `MainForm.CacheKeyFor` | classify by stored keep class |
| iOS | `applicationDidBecomeActive` likely never called (scene-based app) | `ReleaseUpdateChecker.swift` | observe `scenePhase` / `didBecomeActiveNotification` |

## 3. Improvement

Cached URLs are never re-downloaded, so pages go stale (seen on Android, iOS): refetch after an age limit.
