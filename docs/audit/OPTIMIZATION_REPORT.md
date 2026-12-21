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
| Single-file publish | one payload for the MSI | 1,368,955 B exe |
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

## Opportunities evaluated but not implemented

- HTTP/2 for the crawler via OkHttp (adds a dependency for marginal gain).
- Persisting extracted links per page to speed up crawl resumes.
- Streaming non-text responses directly to disk on all platforms
  (implemented on Android only when the fix agent lands it).
