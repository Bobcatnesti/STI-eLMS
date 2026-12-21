# Dynamic audit

Executed builds, runs and tests with actual observed results.
Nothing is marked PASS unless its output was inspected.

## Android - cycle 1 (agent report, reviewed by primary)

Environment: Windows host + phone CPH1877 (Oppo), Android 10 (API 29),
arm64-v8a; Gradle 8.9, JDK 21.

| ID | Test | Expected | Actual | Result |
| --- | --- | --- | --- | --- |
| T1 | `gradle assembleDebug assembleRelease` | Build succeeds | `BUILD SUCCESSFUL in 57s`; debug APK 118,692 B, release 76,106 B; javac deprecation note only | PASS |
| T2 | Install debug APK | Success | `Success` | PASS |
| T3 | Cold launch + screenshot | App starts, page loads | STI homepage rendered, floating menu button visible | PASS |
| T4 | Crash scan (logcat) | No crash | No FATAL / AndroidRuntime exceptions | PASS |
| T5 | Open floating menu | Menu opens | All items shown (Refresh, Cache site, Cache-first, Data saver, Auto-crawl, Wi-Fi only, What to cache, Cache limit, Clear cache, Hide, Debug log) | PASS |
| T6 | Open Debug log dialog | Opens, non-destructive | Checkbox + state block (1555 entries, 256 MB, limit 500 MB) + settings; closed cleanly | PASS |
| T7 | Storage sanity | Cache present | 1,555 entry files + index, 248 MB on disk | PASS |
| T8-10 | 3 relaunch cycles | Stable cold start | COLD starts 791 / 758 / 754 ms, identical rendering, no FATAL | PASS |
| T11 | Leave installed & closed | Not running | `pidof` empty, package installed | PASS |

## Windows - cycle 1 (agent report, reviewed by primary)

Environment: Windows, .NET 8.0.428 (user-local SDK), WebView2 runtime
Edg/159.0.4402.72, phone-independent.

| ID | Test | Expected | Actual | Result |
| --- | --- | --- | --- | --- |
| W1 | `dotnet build windows\STIeLMSCache.Win -c Release` | 0 errors | 0 errors, 1 warning MSB3277 (WindowsBase 4.0 vs 5.0, from WebView2 WPF assembly) | PASS (warning) |
| W2 | Launch exe with `STIELMS_DEBUG_PORT=9225` | Window appears | PID 23696, title `STI eLMS - Caching site...`, Responding | PASS |
| W3 | CDP attach, read `location.href` + title | eLMS URL | `https://elms.sti.edu/user_dashboard`, `STI Education Services Group - Home` | PASS |
| W4 | Navigate to `/user_dashboard`, read title | Navigation OK | Same URL + title returned | PASS |
| W5a | Title reflects crawl | `STI eLMS - Caching: ...` | `STI eLMS - Caching: 48 cached, 8974 queued` | PASS |
| W5b | Responsiveness after 30 s | CDP answers, crawl progresses | CDP answered, `96 cached, 8940 queued` | PASS |
| W6a | System menu mirror in source | Code exists | `GetSystemMenu` + `AppendMenu` popup `STI eLMS` | PASS |
| W6b | System menu at runtime | Extra entries | `count=9` (6 standard + separator + popup) | PASS |
| W6c | Screenshot: no toolbar row | No toolbar | Title bar + WebView only, no toolbar | PASS |
| W7 | Crash scan (event log, 15 min) | No crashes | No entries | PASS |
| W8 | Close app | Process gone | Stopped, CDP endpoint gone | PASS |
| W9 | MSI install (`msiexec /i STIeLMS-1.0.0.msi /qn /l*v`) | Installed | Exit 0, `C:\Program Files\STI eLMS\STIeLMS.exe` + Start-menu shortcut, log: "Installation completed successfully" | PASS |
| W10 | MSI uninstall (`msiexec /x /qn`) | Removed | Exit 0, install dir and shortcut removed, log: "Removal completed successfully" | PASS |

Observations (not failures):

- Crawl throughput 48 -> 96 -> 143 cached in ~40 s (1-2 pages/s) with
  ~8,900 queued: a complete crawl of the site takes hours.
- The MSB3277 warning comes from WebView2's WPF assembly being
  referenced by a WinForms project; harmless at runtime.

## Linux - cycle 1 (agent report, reviewed by primary)

Environment: Ubuntu box (`wyse-muse`), GTK 3.24, WebKitGTK 4.1 2.52.6,
libsoup 3.6.6; built over ssh.

| ID | Test | Expected | Actual | Result |
| --- | --- | --- | --- | --- |
| L1 | Clean build `make` (-O3 -flto) | 0 warnings | Exit 0, zero warnings | PASS |
| L2 | OfflineStore stress test (put/evict/reload) | No crashes | Reproduced: 20/20 seeds segfaulted at -O1; ASan: heap-use-after-free in `append_index_locked` (entry freed by eviction right after insert) | FAIL (bug found) |
| L3 | Same stress test after the fix | No crashes | Plain -O1 40 seeds, -O0 15, -O2 15, ASan/UBSan 25 - all clean | PASS |
| L4 | GUI smoke test (xvfb-run, 10 s) | Window maps, no crash | Window `STI eLMS` 900x800 mapped, ran 10 s, stopped by timeout (124), only environment warnings | PASS |

Note: under Xvfb without a D-Bus session bus, `GApplication` never
activates (a bare GTK probe behaves identically) - with `dbus-run-session`
it starts normally. `linux/tests/gui_smoke.sh` repeats the GUI check.

Still unverified on Linux: real login, crawling and offline-fallback
rendering (need credentials/network in a real desktop session).

## Final cycle-2 verification (primary agent, after all fix batches)

| ID | Test | Expected | Actual | Result |
| --- | --- | --- | --- | --- |
| X1 | Windows Release build + launch | Builds, runs | 0 errors; running, title `STI eLMS - Caching: 0 cached, 1339 queued` | PASS |
| X2 | Linux `make` + `make check-deps` on `wyse-muse` | Compiles clean | 0 warnings, `sti-elms` 84,168 B, dependency check passes | PASS |
| X3 | Android `assembleDebug` | Builds | `BUILD SUCCESSFUL`, `app-debug.apk` 124,007 B | PASS |
| X4 | MSI with real version (agent) | Versioned, upgradeable | `ProductVersion=0.1.42`; 0.1.43 upgrades 0.1.42; downgrade refused; install/uninstall exit 0 | PASS |
| X5 | Linux store stress + threaded test (agent) | No crashes | Plain and ASan/UBSan seeds all ok; TSan not usable with GLib mutexes (documented) | PASS |

## Pending

- Mac-only verification of the Apple apps (no Mac available).


