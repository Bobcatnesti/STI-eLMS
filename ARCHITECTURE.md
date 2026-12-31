# Architecture

## Product model

Five native clients wrap https://elms.sti.edu/ using each platform's WebView. There is no shared runtime; feature parity is maintained manually.

| Port | UI / engine | Crawler | Resource interception |
| --- | --- | --- | --- |
| Android | Java / Android WebView | Java foreground service | Yes, GET |
| Windows | .NET WinForms / WebView2 | C# workers | Yes, GET |
| Linux | C / GTK3 / WebKitGTK 4.1 | C worker threads | No |
| iOS | SwiftUI / WKWebView | Swift workers while active | No |
| macOS | SwiftUI / WKWebView | Swift workers while active | No |

## Navigation and session

- STI / NeoLMS and Microsoft Entra sign-in hosts remain in the embedded WebView; other links use the system browser or an explicit fallback dialog.
- The crawler is narrower than the browser: HTTPS only, on elms.sti.edu and *.sti.edu. Session cookies are sent only to eligible STI hosts and must be re-scoped after redirects.
- Crawl priority is course content, messages, notifications, to-do, calendar, files, finished courses, then other pages. Requests are throttled (750 ms) and back off on HTTP 429/503.
- Normal caps are 20,000 stored pages and 100,000 discovered URLs. Android and iOS lower worker counts and caps on low-memory devices; the other ports use their configured worker policy.
- A cached URL is traversed from its stored content rather than refreshed from the network. Pages can therefore become stale until evicted or cleared.
- The site may invalidate another login for the same account. Run one authenticated app session at a time.

## Offline store

Each port maintains an app-managed store separately from its WebView profile/cache.

Index format (TSV, one record per URL):

| Field | Meaning |
| --- | --- |
| 1 | URL |
| 2 | Payload filename |
| 3 | MIME type |
| 4 | Timestamp (Unix milliseconds) |
| 5 | Uncompressed payload size |
| 6 | Keep class (optional; defaults to 0) |
| 7 | Encoding (optional; defaults to raw) |

Readers accept older five- and six-column indexes. Append new fields only; coordinate format changes across all ports and retain legacy readers during migrations.

Payload filenames are SHA-1 hashes of stored bytes. This provides content-addressed deduplication, not encryption or authenticated integrity. Text resources are compressed when smaller; binaries such as images, audio, video, PDFs and archives are stored raw. Encoding values are 0 = raw, 1 = legacy gzip/zlib/DEFLATE, 2 = zstd with the repository dictionary. Android, Windows and Linux read encoding 2; Apple currently cannot decode it and writes legacy encoding 1.

The size field is uncompressed bytes. Quota accounting is implementation-specific: Android and Windows primarily account stored payload bytes; Linux and Apple account logical entry sizes. The default limit is 500 MB; UI range is 100–8,000 MB.

Eviction runs only when space is needed: entries older than 30 days rank first, then lower keep class, then older entries. TTL is an eviction priority, not a scheduled deletion. Account changes currently demote old entries to keep class -1; they do not bind cache reads to the active account.

## Settings contract

The shared keys are cache_first, block_images, wifi_only, auto_crawl, cache_limit_mb, debug_log, last_user_id and 16 cache_* toggles: enrolled, finished, messages, notifications, todo, calendar, files, other_pages, images, styles, scripts, docs, pdf, video, audio and large_files. Defaults: cache_first, block_images, auto_crawl and debug_log off; wifi_only on; cache_limit_mb = 500. auto_crawl must remain off by default.

## Offline behavior

- Android and Windows intercept eligible GET requests; cache-first/offline mode can return stored payloads to the WebView.
- Linux, iOS and macOS rely on WebKit's HTTP cache and a best-effort main-document fallback. They cannot transparently serve arbitrary cached HTTPS subresources; a fallback page may lack styles, scripts and images.
- Clearing the app cache and clearing the WebView cache are separate operations in the implementation; user-facing Clear cache clears both where supported.

## Security boundary

- Passwords stay in the STI / Microsoft sign-in flow. Cookies, local storage and HTTP cache belong to the persistent WebView profile.
- The app-managed offline store, including its index and payloads, is currently unencrypted. The SHA-1 filename is not a security control.
- Account switching demotes old entries but may leave their content readable. Clear the cache before handing a device or account to another user.
- Debug logs are disabled by default and bounded to 300 lines, but may contain URLs and operational metadata. Review exports before sharing.
- Application-level encryption must cover metadata as well as payloads. Protecting the offline store alone does not prove that WebView profile data is encrypted.
