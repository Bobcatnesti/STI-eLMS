# Audit history

## Cycle 1 - first full multi-platform audit

Baseline commit: `f679862`.

Performed: static audits of Android, Windows, Apple code and documentation
by three independent agents; dynamic audits of Android (phone) and Windows
(desktop) by two more agents; Linux port finished in parallel and compiled
on an Ubuntu box.

Results:
- Dynamic: Android 11/11 PASS, Windows 11/11 PASS (see DYNAMIC_AUDIT.md).
- Static: 42 Android, 33 Windows, 24 Apple and 26 documentation findings
  (see STATIC_AUDIT.md and FINDINGS.md).
- No Critical severity findings.

Fixes landed from cycle 1: documentation corrections (root README,
workflow destinations), platform fix batches delegated to agents, and
installer packaging (deb/msi/dmg/ipa) added to CI.

The intermittent Linux store crash was root-caused and fixed in cycle 1
(heap-use-after-free in offline_store_put: eviction could free the entry
before its index line was written; covered by linux/tests/store_stress.c
and clean under ASan afterwards).

## Loop rounds (optimize-audit) - after cycle 3

Four platform agents ran the Optimize -> Dynamic -> Static loop independently
(Android, Windows, Linux, Apple), each capped at 2-3 cycles and each stopping
at "clean, ready to commit" without pushing. Results:

- Windows: per-thread zstd contexts (8x faster compression), capped chunked
  reads, background clear/limit.
- Apple: lock-scoped store work, startup preload, orphan sweep, memoized
  category sizes, download path reservation. Inspection only (no Mac).
- Android: amortized eviction, O(n) category deletion, four more API-24 crash
  sites found by lint, Turkish-locale host fix, manual redirects with per-hop
  cookie scoping, stale-finish guard. Phone-tested.
- Linux: lookup-free eviction sort, crash-safe atomic index compaction, sized
  read buffer, Makefile relink fix, https-only cookies, scheme allow-list,
  generation guards. `make check` + ASan clean on Ubuntu.

## Loop 4 (optimize-audit)

Four platform agents (Android, Windows, Linux, Apple) ran the
Optimize -> Dynamic -> Static loop in parallel, capped at 3 cycles, each
stopping at "clean, ready to commit" without committing or pushing. All
four reached the exit condition on this host; Android and Windows are
build-verified, Linux and Apple are inspection-only.

- Android: 6 optimizations (pooled zstd decompress context 2.1x on page
  reads, SHA-1 outside the store lock, memoized online check, canonicalize
  fast path, visitor outside the lock, Gradle caches) and 3 fixes
  (UI-hidden trim no longer pauses the crawl, prune on API 21 libcore,
  popup leak). assembleDebug/Release, lint (0 errors) and storecheck pass.
  On-device runtime test not run.
- Windows: 6 optimizations (exe -4.2% / -85,993 B by dropping the unused
  WebView2 WPF assembly, eviction -32% per put at the limit, cheaper store
  lookup and read, fewer per-put allocations, theme probe paused when
  hidden) and 2 fixes (MSB3277 conflict, Clear exception handling). Release
  builds with 0 warnings, StoreCheck 13 groups, MSI pipeline verified. MSI
  install not run.
- Linux: 7 optimizations (per-thread zstd contexts, read outside the lock,
  no duplicate payload writes, no startup directory scan, no markup copy,
  lazy debug formatting, settings written only on change) and 4 fixes
  (render-URI traversal, 429 retry ordering/cap, HTML entity decoding,
  Flatpak Downloads access). NOT RUN: no GTK toolchain and no WSL distro on
  this host.
- Apple: 5 optimizations (`@autoclosure` logging, one URL parse per link,
  filename orphan sweep, bounded per-crawl `URLSession`, `limitBytes`
  clamp) and 2 fixes (per-hop cookie re-scoping on redirects - the security
  one - and the overflow trap). NOT RUN: no Mac/Swift toolchain; iOS and
  macOS kept byte-identical.

## No-browser hardening round (after loop 4)

Goal: no silent failure when a link cannot be opened or the embedded engine
is unavailable, with a user-chosen in-app fallback and no automatic
installs. One fresh agent per platform, each exploring the repo from
scratch.

- Android: WebView-creation guard with a guidance screen, guarded sign-in
  popup, link dialog (URL, Copy link, Open inside the app for web links).
  Verified: assembleDebug, lint (0 errors, no NewApi), installed and
  started on device without a crash.
- Windows: WebView2-missing guide (Download WebView2 -> developer
  .microsoft.com page, Retry re-runs init without restart) and
  Copy/Open-inside link dialog with a one-shot navigation allowance.
  Verified dynamically: guide shown with a fake runtime folder, Retry
  re-entered safely, install-then-retry succeeded; Release build 0
  warnings, StoreCheck PASS, GUI smoke exit 0.
- Linux: failure dialog (URL, Copy link, Open inside), parent-window
  lifetime guards, engine-unavailable helper. Verified on wyse-muse: clean
  `make` with 0 warnings, `make check` (stress, gzip fallback, threaded
  store, GUI smoke) and an ASan/UBSan harness of the dialog path.
- Apple: external-link alert with Copy Link / Open in App, one-shot
  allowance against alert loops, WebContent crash counter with guidance.
  NOT RUN (no Mac); inspection only.

Follow-up gaps: real desktop click on an unopenable link, real
login/crawl, packaging builds, Apple compilation in CI.
