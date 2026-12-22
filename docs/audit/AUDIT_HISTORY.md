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
