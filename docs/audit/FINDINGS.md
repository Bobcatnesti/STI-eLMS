# Consolidated findings tracker

Cross-validated issues from the static and dynamic audits.
Status: FIXED, IN PROGRESS, OPEN, BY DESIGN, DOC ONLY, SKIPPED.

Details for each ID are in `STATIC_AUDIT.md` (static) and
`DYNAMIC_AUDIT.md` (executed tests).

## By status

### FIXED (this cycle)

| ID | Platform | Summary | Evidence |
| --- | --- | --- | --- |
| D1 | docs | Root README platform table now includes macOS | README.md |
| D2 | docs | Root README minSdk corrected to 21 | README.md |
| D3 | docs | Downloads claim moved out of "all platforms" | README.md |
| D12 | docs | Repository layout section added (scripts, assets, docs, packaging) | README.md |
| D4 | CI | macOS job added (build + DMG), every platform now built | build-release.yml |
| D18 | CI | Explicit xcodebuild destinations | build-release.yml |
| D19 | CI | Swallowed sdkmanager license step removed | build-release.yml |
| D20/D21 | docs | Audit document set created, table cleaned up | docs/audit/ |

### IN PROGRESS (platform fix agents)

Apple (A1..A21, docs D9-D11, D22, D25).

### FIXED (Windows batch, agent report)

Windows F01..F11, F15..F20, F22, F23, F25, F26, F27, F28, F29, F30, F33 -
28 findings fixed, rebuilt and smoke-tested, MSI install/uninstall verified.
Left as documented TODOs: F05/F13 (cookie host scoping), F31 (UI-thread
store lookups).

### BY DESIGN (user decision)

| ID | Summary |
| --- | --- |
| Android F-01 / Windows F01 | Account switch demotes old entries instead of deleting (user chose "override instead of delete"); the misleading comments are being corrected |
| Docs D16 | Releases are published even if a platform job fails ("always release" was requested); asset links are best-effort |
| Android F-34 | Release APK signed with the debug key (personal sideloading) |

### OPEN / SKIPPED (documented, not fixed)

| ID | Platform | Reason |
| --- | --- | --- |
| F-15, F-16, F-17, F-26, F-30, F-33, F-35..F-39, F-42 | Android | Low/Info, larger design work or unverifiable here; TODOs left in code where relevant |
| A11, A16, A23 | Apple | Larger refactors / App Store only; TODO comments |
| D13, D14 | Linux | Linux README/deps - owned by the Linux work |
| D15, D17 | CI | Cosmetic |
| D26 | docs | External site behavior |

## Cycle 2 - Android re-audit (after the fixes)

New findings from re-inspecting the fixed code (R-01..R-13 in the agent
report):

| ID | Sev | Finding | Status |
| --- | --- | --- | --- |
| R-01 | Med | `queue.removeIf` is API 24 - crash on Android 5-6 | FIXED (iterator loop) |
| R-02 | Med | `List#sort` is API 24 - crash on Android 5-6 during eviction | FIXED (`Collections.sort`) |
| R-03 | Med | A stale `onFinished` can orphan a newly started crawl | OPEN |
| R-04 | Med | Cookie-on-redirect leak only partially closed | OPEN |
| R-05 | Med | Markup/CSS still buffered in memory | OPEN (accepted) |
| R-06 | Low | Store index load still on the main thread in some paths | OPEN |
| R-07 | Low | Prune is O(k*n) on the UI thread | OPEN |
| R-08..R-13 | Low/Info | Popup tracking, putStream atomicity, orphan sweep, redirect alias, duplicate finish notification, volatile reads | OPEN |

Dynamic re-verification: 13/13 executed tests PASS (builds, 3 cold
launches 581-631 ms, menu, debug dialog, session-expiry self-stop,
injected-seed progress notification with ETA/storage, stop, memory-pause
timeout, store integrity 1675 entries with 0 orphans, manifest flags,
final login-gate build). BLOCKED without credentials or an API 21 device:
login/Entra popup/account switch, redirect leak, API 21 runtime.

## Cross-platform issue families

| Family | IDs | Status |
| --- | --- | --- |
| Retry lost through the dedupe set | Android F-03, Windows F03, Apple A1 | Decided, fixes in progress per platform |
| Unbounded response buffering | Android F-02, Windows F06, Apple A4 | Same |
| Per-account cache isolation | Android F-01, Windows F01 | By design (demote) |
| External URI/scheme handling | Android F-06/F-09, Windows F04/F14 | Same |
| README drift | Android F-27..F29, Windows F27, D1..D12 | Partly fixed, rest assigned |
