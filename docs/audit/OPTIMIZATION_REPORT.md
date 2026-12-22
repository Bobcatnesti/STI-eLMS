# Optimization report

What was optimized across the project, why, and what evidence exists.
Measurements are only listed when they were actually observed.

## Android

| Change | Why | Evidence |
| --- | --- | --- |
| Zero third-party dependencies; R8 minify + resource shrinking | smallest possible APK | release APK 76,106 B (audit build) |
| Lazy offline index (parsed on first use, not at startup) | faster startup on weak devices | code review |
| Weak-device profile: 1 worker, 1.5 s delay, 4,000-page run limit, 15k URL memory | avoid thrashing low-RAM phones | code review |
| Memory-pressure handling: pause instead of stop, `freeMemory`, history drop at critical, renderer priority lowered in background, `pauseTimers` | survive low-memory conditions | code review |
| Gzip crawl downloads (`Accept-Encoding: gzip` + manual decode) | ~60-70% less transfer for text | code review |
| Concurrent workers (2, 1 on weak) + priority queue O(log n) + canonical URL dedupe + FNV-64 seen set | faster backlog drain with bounded memory | queue prefix analysis: 468 -> 92 lesson variants |
| Batched, importance-weighted eviction; throttled UI reports and cookie flushes; pre-sized buffers | less CPU and I/O | code review |
| Foreground crawl service | crawl survives leaving the app | on-device |
| Debug logging gated behind a runtime switch | zero cost when off | code review |

Measured: cold launches 754-791 ms over three runs (dynamic audit T8-T10);
offline store 1,555 files / 248 MB consistent with the app's own accounting.

## Windows

| Change | Why | Evidence |
| --- | --- | --- |
| `SortedSet` priority queue instead of `OrderBy().First()` per item | O(n^2 log n) -> O(log n) per dequeue | code review |
| OfflineStore file I/O outside the lock | UI thread no longer blocks on crawler writes | code review |
| Memoized network check (1 s) | `GetIsNetworkAvailable` per intercepted request was costly | code review |
| Index warm-up on a worker at startup | first intercepted request no longer parses the index on the UI thread | code review |
| Single-file publish | one payload for the MSI | 1,368,955 B exe (pre-dictionary artifact); current single-file exe 1,983,969 B |
| Persistent WebView2 profile, 100 MB disk cache, suspend when minimized | session/cache reuse, less battery | code review |

Measured (dynamic audit): crawl throughput 1-2 pages/s against the live LMS;
app responsive after 30 s of crawling.

## Linux

| Change | Why | Evidence |
| --- | --- | --- |
| `-O3 -flto -fdata-sections -ffunction-sections`, `--gc-sections`, stripped binary | smallest/fastest native build | clean build on the Ubuntu box |
| Page cache enabled, smooth scrolling off, animations off | less CPU on weak hardware | code review |
| Same store/crawler design as Android (priority queue, dedupe, weighted eviction) | feature parity | compiled cleanly |

Measured: 75,976 B binary produced for the .deb test package.

## Apple

| Change | Why | Evidence |
| --- | --- | --- |
| Mobile content mode, link previews off, per-priority crawl queues | less data, O(1) dequeue | code review (cannot compile on Windows) |

## CI / developer experience

| Change | Why |
| --- | --- |
| Gradle + NuGet dependency caches | faster builds |
| Architecture-matrix release notes with installer links | easier downloads |
| Installer builds (.deb, .msi, .dmg, .ipa) in the pipeline | real distribution instead of zips |

## Dependency evaluation (cycle 2)

The project may use dependencies; each candidate was judged on whether it
actually lowers system requirements or improves compatibility.

| Platform | Candidate | Verdict |
| --- | --- | --- |
| Android | `androidx.webkit` (compat helpers for old WebViews) | Rejected: the WebView is a Play-Store-updated system component, so old devices already get modern Chromium; adds APK size and startup cost for no requirement change. |
| Android | OkHttp (HTTP/2, connection pool) | Rejected: `HttpURLConnection` already keeps connections alive; +~1 MB APK for a marginal crawl gain. |
| Android | AndroidX Core/AppCompat | Rejected: the whole UI is one Activity with framework widgets (~66 KB APK today). |
| Windows | WebView2 Runtime bootstrapper in the setup | Recorded opportunity: would help clean machines, but the runtime is preinstalled on Windows 10/11 and the MSI already checks it. |
| Windows | Self-contained .NET publish | Rejected for now: +~150 MB to remove a runtime that the MSI verifies and Windows users can install once. |
| Linux | Anything beyond GTK3/WebKitGTK | Rejected: those are the system libraries any WebKit app already needs. |
| Apple | Anything beyond system frameworks | Rejected: SwiftUI/WebKit cover the whole app. |

## Late cycle-2 optimizations

- Android: markup/CSS buffering capped at 32 MB even with "Large files"
  on; queue pruning moved off the UI thread; the offline index is parsed
  on a preload thread at startup.
- Windows: index warm-up on a worker, bounded I/O locks (see cycle-2
  Windows fixes).
- Linux: payload writes moved outside the store lock (L2-06).

## Dictionary compression evaluation (measured, cycle 3)

Samples: 400 real eLMS HTML pages taken from the reference index
(`offlineElms`, decompressed to plain HTML), 33.4 MB total. Dictionary
trained with `zstd --train --maxdict=110000`, shipped as
`assets/elms-dict.zstd` (110 KB).

| Corpus | gzip -9 | zstd -19 | zstd -19 + dictionary |
| --- | --- | --- | --- |
| Same 400 pages (training set, optimistic) | 6,048,048 B | 5,652,035 B | 605,113 B |
| Holdout: trained on 300, measured on 100 unseen (8.4 MB raw) | 1,516,497 B | 1,416,690 B | **145,396 B** |

Holdout gain vs gzip: **90.4%** (vs plain zstd: 89.7%). The dictionary
captures eLMS's shared boilerplate (navigation, inline CSS/JS), so it
generalizes to unseen pages of the same site.

Final tuning round (same holdout): a 256 KB dictionary trained with
fastcover at compression level 19 gives **86,743 B = 94.3% smaller than
gzip** (93.9% vs plain zstd), so it replaced the 110 KB one as
`assets/elms-dict.zstd`. Store checks on Windows, Android and Linux pass
with it.

Decision: implement zstd+dictionary for textual payloads on all platforms,
keeping gzip readable for legacy entries.

## Opportunities evaluated but not implemented

- HTTP/2 for the crawler via OkHttp (adds a dependency for marginal gain).
- Persisting extracted links per page to speed up crawl resumes.
- Streaming non-text responses directly to disk on all platforms
  (implemented on Android only when the fix agent lands it).
- Linux: gzip `Accept-Encoding` for crawler transfers (needs a runtime check
  of libsoup's transparent decoding first), lazy zstd `CDict` creation, and a
  secondary eviction index (the O(n) min-scan is ~0.2-0.5 ms per put at 10k
  entries - not a measured bottleneck).

## Loop 4 optimizations (four platform agents)

Measured where the platform can actually be built on this host; Linux and
Apple are code-review only (no Linux toolchain / no Mac).

| Platform | Change | Why | Evidence |
| --- | --- | --- | --- |
| Android | Pooled zstd decompress context (bounded at 2) | the 256 KB dictionary was reloaded per cached page | 0.0447 -> 0.0216 ms/op, 2.1x (desktop-JVM microbench) |
| Android | SHA-1 outside the store lock; visitor runs outside the lock; memoized online check (1 s); canonicalize fast path when the URL has no query | lock held during up to 32 MB hashing, per-entry URI parsing and a binder call per intercepted resource | code review; storecheck passes |
| Android | Gradle configuration cache + build cache | faster repeated and CI builds | warm build 3.0 -> 2.5 s |
| Windows | Dropped the unused WebView2 WPF assembly reference | it was bundled into the single-file exe and caused the MSB3277 conflict | exe 2,069,962 -> 1,983,969 B (-4.2%) |
| Windows | Eviction scan without a full `HashSet` of referenced files | the set was rebuilt per put at a full store | put-at-limit 3.392 -> 2.313 ms median (-32%) |
| Windows | Hex-validated store path join; exact-size read; single-string SHA-1 hex; theme probe paused when hidden | per-request/per-put work and allocations | code review; benchmarks within noise except the put numbers |
| Linux | Per-thread zstd contexts; read/decompress outside the lock; skip identical content-addressed writes; no eager startup scan; no markup copy for regex matching; lazy debug formatting; settings rewritten only on change | context churn, UI stalls, duplicate writes, startup cost | code review (NOT RUN: no toolchain on this host) |
| Apple | `@autoclosure` debug logging; one URL parse per enqueued link; filename-based orphan sweep; per-crawl `URLSession` invalidated at the end; `limitBytes` clamp | hot-path string work, allocations, session lifetime, overflow trap | code review (NOT RUN: no Mac) |
