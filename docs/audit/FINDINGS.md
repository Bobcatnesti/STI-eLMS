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

## Cycle 2 - Apple re-audit (after the fixes)

Cycle-1 fixes verified: A1, A5, A6, A7, A9, A10, A12, A14, A17, A18, A19, A24.
Resolved by documentation: A2. Partial: A3, A13, A20. Open as declared
TODOs: A4, A11, A16, A22, A23.

New findings (A2-01..A2-19):

| ID | Sev | Finding | Status |
| --- | --- | --- | --- |
| A2-03 | Med | NetworkMonitor starts "unknown" and is first created inside startCrawl -> the first crawl after launch is always rejected, auto-crawl silently lost | Fix delegated |
| A2-01 | Med | Crawler CookieJar drops Domain/Path/Expires/Secure and ignores the request URL | Fix delegated |
| A2-02 | Med | Set-Cookie attributed to the request URL, not the final URL (pollutes WKHTTPCookieStore) | Fix delegated |
| A2-04 | Low | 429 requeue happens before the 30 s sleep; no retry cap | Fix delegated |
| A2-05 | Low | take()/inFlight race can drop a worker early | Fix delegated |
| A2-07 | Low | lastRemoteURL can itself be a login URL | Fix delegated |
| A2-08 | Low | macOS Back/Forward state stale after failed navigation | Fix delegated |
| A2-10 | Low | NetworkMonitor flags read from worker threads without synchronization | Fix delegated |
| A2-11 | Low | Some main-thread disk I/O remains (limit changes, previews, debug sheet) | Fix delegated |
| A2-12 | Low | Preview temp files accumulate during a session | Fix delegated |
| A2-13 | Low | Store put can append an index line for an entry evicted in the same call | Fix delegated |
| A2-17 | Info | Audit docs stale; two unused imports | Fix delegated |
| A2-19 | Low | No @MainActor annotations (Swift 5.9 warnings now, errors under Swift 6) | Fix delegated |
| A2-06, A2-09, A2-14, A2-15, A2-16, A2-18 | Low/Info | Heuristic login gate, @State capture, duplicated files, buffering, privacy manifest, #Preview availability | Open / by design / Mac-only |

## Cycle 3 - delta audits of the cycle-2 fixes

### Android + Windows (agent report)

| ID | Sev | Finding | Status |
| --- | --- | --- | --- |
| C3-06 | High | MSI prerequisite LaunchCondition can never be satisfied (wrong registry bitness + non-existent value name) - MSI refuses to install | Fix running |
| C3-09 | Med | Cookie header still forwarded to cross-host redirect targets (proven with a local 302) | Fix running |
| C3-08 | Low | Index parse outside the lock overlaps index writers (sharing violation drops a page) | Fix running |
| C3-01 | Med | 32 MB markup cap still peaks at ~2-4x in heap (BAOS + copy + String per worker) | Fix running |
| C3-10..C3-13 | Low | Stale Finished guard vs _crawlStarting, single-file publish implies self-contained, MSI version bounds/re-runs, setup payload assertions | Fix running |
| C3-02..C3-05 | Low/Info | Silent over-cap drop, unsynchronized static crawler read, preload lambda capture, formatting | Fix running |

Verified clean in the same report: cap stream semantics, prune thread-safety, preload double-load safety, crawl guard, MSI version flow end-to-end, OperationCanceled panel fix.

### Linux (agent report; agent had no sudo, used user-local tools only)

| ID | Sev | Finding | Status |
| --- | --- | --- | --- |
| C3L-01 | Med | Redirect cookie re-scoping silently disabled on libsoup < 3.4 | Fix running |
| C3L-02 | Low | Cookie also attached to plain http:// requests | Fix running |
| C3L-03 | Low | Cookie provider returns the whole snapshot for any allowed host | Fix running |
| C3L-04 | Low | Streaming path still buffers up to 256 MB per worker | Fix running |
| C3L-05 | Low | Clear cache leaves .tmp/orphan payloads | Fix running |
| C3L-06 | Low | Crash window between rename and index append can desync metadata | Fix running |
| C3L-07..C3L-12 | Low/Info | final_url leak, test gaps, tmp collisions, gui_smoke pkill scope, gate/crawler host mismatch, weak post-login check | Fix running |
| C3L-13 | Info | Store tests not wired into make/CI | Fix running (`make check`; CI by primary) |

Account-switch cache demotion did not exist on Linux or Apple - being added to Linux now and to Apple after its fix agent finishes.

### Apple (agent report)

| ID | Sev | Finding | Status |
| --- | --- | --- | --- |
| C3A-01..C3A-08 | Low | auto-crawl restart latch, Set-Cookie split edge cases, domain matching, README claims, MainActor witnesses, off-main cookie store access, preview races, docs | Fix running |
| C3A-09..C3A-11 | Info | Backoff checked after pop, stale tracker docs, dropped URL stays in seen | Info / docs |

No High or Medium Apple findings; the cycle-2 fixes verified sound by inspection.

## Cross-platform issue families

| Family | IDs | Status |
| --- | --- | --- |
| Retry lost through the dedupe set | Android F-03, Windows F03, Apple A1 | Decided, fixes in progress per platform |
| Unbounded response buffering | Android F-02, Windows F06, Apple A4 | Same |
| Per-account cache isolation | Android F-01, Windows F01 | By design (demote) |
| External URI/scheme handling | Android F-06/F-09, Windows F04/F14 | Same |
| README drift | Android F-27..F29, Windows F27, D1..D12 | Partly fixed, rest assigned |
