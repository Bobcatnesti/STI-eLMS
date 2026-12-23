# Linux wrapper - code and maintenance guide

Developer-facing guide to the Linux wrapper (C, GTK3, WebKitGTK 4.1): how the code is organized, how the pieces interact, and what to watch out for when changing them. Dependency packages and build/run/install commands live in `linux/PLATFORM_GUIDE.md` - this document does not repeat them.

## 1. What this platform is

A native GTK3 application around <https://elms.sti.edu/> (STI's NeoLMS behind Microsoft Entra ID SSO), written in C against WebKitGTK 4.1. `linux/src/main.c` creates one `GtkApplicationWindow` with a toolbar (Back / Refresh / Menu), a WebKit view, an offline info bar and a status line.

What makes it more than a browser shell:

- A persistent WebKit website data directory, so cookies, local storage and the HTTP cache survive restarts.
- An offline crawler (`site_crawler.c`) that walks the logged-in eLMS site and writes pages and assets into the shared-format offline store (`offline_store.c`).
- Cache controls in the menu (cache-first, data saver, per-type filters, size limit, clear/prune), persisted in `settings.conf`.

The platform constraint that shapes the design: WebKitGTK 4.1 has no request interception API, so the app cannot serve arbitrary HTTP requests from the offline store. Offline serving is best-effort - only a failed main-frame navigation to a cached HTML/XML page falls back to a `file://` rendering of the cached copy (`try_offline_fallback` in `main.c`); subresources are not rewritten. The application id is `ph.sti.elmscache`; the binary is `sti-elms`.

It only builds on Linux: the Makefile needs the GTK and WebKitGTK development packages.

## 2. Stack and project layout

C with GLib, GTK3, WebKitGTK 4.1, libsoup 3, zlib and zstd.

Makefile facts:

- `PKGS := gtk+-3.0 webkit2gtk-4.1 libsoup-3.0`.
- Release flags: `-O3 -flto -DNDEBUG -Wall -Wextra -Wno-unused-parameter -fdata-sections -ffunction-sections`; link flags include `-flto -Wl,--gc-sections -Wl,-O1 -Wl,--as-needed -Wl,-s`; libraries `-lz -lzstd`.
- `check-deps` requires WebKitGTK 4.1 >= 2.40 (`webkit_web_view_evaluate_javascript`), GLib >= 2.74 (`G_APPLICATION_DEFAULT_FLAGS`), libsoup >= 3.4 (`SoupMessage::restarted` re-scopes the Cookie header after redirects) and libzstd.
- `SRC := src/main.c src/settings.c src/debug_log.c src/offline_store.c src/site_crawler.c`; `PREFIX ?= /usr/local`.
- `ELMS_DICT := $(realpath ../assets/elms-dict.zstd)` - empty if the file is absent, in which case the store falls back to gzip.

| Path | Role |
| --- | --- |
| `linux/src/main.c` | GTK application: window, menu, cookies, crawl orchestration, offline fallback, downloads, page-theme following |
| `linux/src/offline_store.{c,h}` | Thread-safe disk store: TSV index plus content-addressed payload files |
| `linux/src/site_crawler.{c,h}` | Priority-queue crawler with worker threads |
| `linux/src/settings.{c,h}` | Small locked key=value preference store |
| `linux/src/debug_log.{c,h}` | 300-line in-app log, mirrored to stderr when enabled; disabling clears it |
| `linux/data/` | `.desktop` entry and icon installed by `make install` |
| `linux/tests/` | `store_stress.c`, `store_threads.c`, `run_stress.sh`, `gui_smoke.sh` |
| `packaging/linux/` | `build-deb.sh` (.deb) and `ph.sti.elmscache.yml` (Flatpak) |

`make install` puts the binary in `$(PREFIX)/bin/sti-elms`, the desktop file and icon under `$(PREFIX)/share`, and `elms-dict.zstd` into `$(PREFIX)/share/sti-elms/`.

## 3. Entry point and lifecycle

`main()` (bottom of `main.c`) initializes `app.cookie_lock`, creates `GtkApplication` with id `ph.sti.elmscache` and `G_APPLICATION_DEFAULT_FLAGS`, connects `activate` to `on_activate`, and runs `g_application_run`. All state lives in one file-static `AppState app`.

`on_activate`:

1. If `app.window` already exists (second activation), only presents it.
2. Disables GTK animations and installs one screen-level `GtkCssProvider` (`app.chrome_css`) for the toolbar/status theme colors.
3. Creates `$XDG_DATA_HOME/STIeLMSCache` and `$XDG_CACHE_HOME/STIeLMSCache` (0700) via `g_get_user_data_dir()` / `g_get_user_cache_dir()`.
4. Calls `settings_init(data_dir)`, enables the debug log from settings, creates the `OfflineStore` (limit `cache_limit_mb`, default 500 MB) and sets `offline_render_dir = <data>/offline-render`.
5. Builds a `WebKitWebsiteDataManager` (`base-data-directory` = data dir, `base-cache-directory` = cache dir) and a `WebKitWebContext` from it. If the context cannot be created, `report_engine_unavailable()` shows a message and the app quits instead of dereferencing NULL.
6. Creates the `WebKitWebView`, enables JavaScript, HTML5 local storage/database and the back/forward page cache, disables smooth scrolling, and requires a user gesture for media playback.
7. Connects `decide-policy`, `create`, `load-failed`, `load-changed`, `web-process-terminated` on the view, and `download-started` on the context.
8. Registers the `stielmsTheme` script message handler and injects `THEME_WATCH_SCRIPT` into top frames at document start.
9. Builds the window (900x800, title "STI eLMS"), toolbar, offline bar, view and status label, applies web settings, and loads `https://elms.sti.edu/`.

`on_window_destroy` is the teardown counterpart: destroys a pending popup, NULLs every widget pointer that async callbacks may touch, removes and drops the CSS provider, bumps `theme_generation`, stops and unrefs the crawler, drops the UI's store reference, frees the URI strings, frees the cookie snapshot under `cookie_lock`, and clears the context and data manager. The process exits with the GTK application.

## 4. Component map

**`AppState` (main.c)** is the UI hub. Important fields: `store`, `crawler`, `web_view`, `popup`, `context`, `data_manager`, menu item pointers, `offline_fallback_uri`, `offline_render_dir`, `last_sti_uri`, the cookie snapshot `cookies` guarded by `cookie_lock`, `pending_crawl_starts`, `crawl_generation`, `theme_generation`, `auto_crawl_started`, `syncing_menu`, `popup_folding`.

**`OfflineStore` (offline_store.c)** is opaque outside the store. Internals: `GMutex lock`; atomic `ref_count`; `dir` and `index_path`; `GHashTable *index` mapping URL to `OfflineEntry { file, mime, time, size, keep_class, encoding }`; `GHashTable *file_refs` mapping payload file name to reference count; `total_size`; `max_bytes`; lazy-load flag `loaded`; `appends_since_compact`; `puts_in_flight`; immutable `ZSTD_CDict`/`ZSTD_DDict`.

**`SiteCrawler` (site_crawler.c)**: `OfflineStore *store` (owns a reference), `start_url`, `user_agent`, `cookie_provider`, `require_wifi`, a copied `SiteCrawlerListener`, atomic `ref_count`, `GMutex lock` + `GCond cond`, a binary-heap `TaskHeap`, `seen` (64-bit hashes), `completed_ids`, counters (`cached`, `in_flight`, `processed`, `workers_left`), `running`, `stop_reason`, the `sequence` counter and `prune_seq` watermark, compiled `GRegex`es.

**Settings (settings.c)** is process-global: `GMutex settings_lock`, `GHashTable *settings_values`, `gchar *settings_path`. `settings_init` is idempotent via a function-static flag.

**Debug log (debug_log.c)**: `GMutex debug_lock`, `GQueue *debug_lines`, atomic `debug_enabled`; `DEBUG_LOG_MAX_LINES` is 300. `debug_log_set_enabled` clears the queue only on the enabled -> disabled transition (enabling never clears).

## 5. Data flow

### 5.1 Startup and login

- After startup the view loads `HOME_URL` (`https://elms.sti.edu/`). Entra ID redirects stay in-app because `INTERNAL_SUFFIXES` includes `sti.edu`, `neolms.com`, `microsoftonline.com`, `microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`, `msauth.net`, `msftauth.net` and `windows.net`.
- On every finished load, if at least 30 s passed since `last_cookie_us`, `refresh_cookies(HOME_URL)` snapshots the WebKit cookie jar. `on_cookies_fetched` copies each `SoupCookie` into `app.cookies` under `cookie_lock` (cookies, not a flattened header, so the crawler can filter per request host). A failed fetch keeps the previous snapshot.
- `crawler_cookie_provider` (worker thread) matches each cookie's domain against the request host with `cookie_matches_host` (`.sti.edu` covers subdomains; an empty domain is treated as a host-only match), joins `name=value` with `"; "`, and returns an allocated header or NULL.
- Auto-crawl: on a finished load whose URI contains `user_dashboard`, when `auto_crawl_started` is false and `auto_crawl` is enabled, it sets the flag and calls `request_cookies_then_start_crawl(wifi_only)`.
- Login gate: `request_cookies_then_start_crawl` evaluates the JavaScript `document.querySelector('a[href="/log_in/form"]') ? 'loggedout' : 'loggedin'`. `on_login_checked` fails closed: an error or NULL result reports "Login check failed - not caching"; `loggedout` asks the user to log in; the current URI must satisfy `uri_is_logged_in_elms` (host `sti.edu` or a subdomain, and not a login page - host containing `login`/`microsoftonline`, or path containing `/log_in`/`/login`). Then `pending_crawl_starts` is incremented and cookies are refreshed; when the async fetch completes and the counter reaches zero, `start_crawl_now` runs only if `cookies_have_session` found a cookie whose name contains `sess`, `auth`, `token` or `login`, or equals `jwt`/`sid`. Otherwise the status line says "No session cookie - log in to eLMS first".
- A finished load on `/log_in` or `login.microsoftonline` stops the crawler, resets `auto_crawl_started` and reports "Logged out - caching stopped".
- On the dashboard, `check_account_switch` runs a JS regex over `documentElement.innerHTML` for `/user/(show|information|enrolled|completed)/(\d+)`. When the id differs from `last_user_id`, `offline_store_demote_all(store, -1)` demotes the old account's entries and the setting is updated (only when it changed).

### 5.2 Browsing

- `on_decide_policy` handles `NAVIGATION_ACTION` and `NEW_WINDOW_ACTION`. It allows the offline render document (`is_offline_render_uri` compares the exact resolved path `<offline-render>/offline-page.html`) and internal URIs (`is_internal_uri`: http/https on an `INTERNAL_SUFFIXES` host, `about:blank`, or NULL). Anything else goes through `open_external` and the decision is ignored.
- `open_external` only accepts http, https, mailto, tel and sms (`is_safe_external_scheme`) and launches the default handler. On failure, an idle callback shows one modal dialog at a time (`open_failure_active`) with Close, Copy link, and "Open inside the app" for web URIs.
- Popups (`target="_blank"`, `window.open()`): `on_create` returns a hidden related `WebKitWebView`; `on_popup_decide_policy` folds the URI into the main view when internal (otherwise opens it externally) and ignores the popup navigation; `on_popup_load_changed` folds committed/finished URIs; `on_popup_map` hides the toplevel; `destroy_popup` tears it down. The session stays in one cookie jar.
- Downloads: `on_download_started` sets `allow_overwrite` FALSE and connects destination/finished/failed handlers. `unique_download_path` writes to the Downloads folder (or home) and never overwrites: `name.ext` becomes `name (n).ext`. The status line reports the destination or the error.
- Data saver toggles `auto_load_images` and reloads; cache-first switches the context cache model between `WEBKIT_CACHE_MODEL_WEB_BROWSER` and `WEBKIT_CACHE_MODEL_DOCUMENT_VIEWER` (`apply_web_settings`).
- A crashed or OOM-killed web process is reported by `on_web_process_terminated` with a Close/Reload dialog (one at a time via `engine_dialog_active`); Reload restarts the process.
- Page theme: after each finished load, `probe_page_theme` runs `PAGE_THEME_SCRIPT`, which samples the body/document background, computes luminance `(0.299R + 0.587G + 0.114B)/255`, treats < 0.5 as dark, and adds/removes a `stielms-scrollbar` style element with dark scrollbar CSS. `apply_chrome_theme` toggles GTK's `gtk-application-prefer-dark-theme` and loads toolbar/status CSS. `THEME_WATCH_SCRIPT` is a `MutationObserver` on `document` that debounces 150 ms and posts changes through `window.webkit.messageHandlers.stielmsTheme`; `on_theme_message` re-probes. Late results are dropped when `theme_generation` no longer matches.

### 5.3 Crawling

- `start_crawl_now(require_wifi)` refuses if a crawl is running, requires `site_has_internet()`, and drops the previous crawler reference. The seed is the current URI if `site_crawler_url_allowed`, else `last_sti_uri` if allowed, else `HOME_URL`. It reads the WebKit user agent, bumps `crawl_generation`, builds a `SiteCrawlerListener` carrying that generation as `user_data`, creates and starts the crawler.
- `site_crawler_url_allowed` is true only for `sti.edu` and `*.sti.edu` - the only hosts ever fetched or given cookies. NeoLMS hosts stay in-app for browsing but are not crawled.
- `site_crawler_start` is ignored while workers of a previous run are still exiting (`workers_left > 0`). Otherwise it sets `running`, seeds the queue, and creates `worker_count` threads: `g_get_num_processors() <= 2 ? 1 : 2`. Each worker takes its own reference; thread handles are unref'd.
- Queue entries are `CrawlTask { url, priority, seq, attempts }` in a binary heap ordered by category priority, then insertion sequence. Categories from `category_of_locked` (path based): inbox/message -> messages; notification; to_do/todo; calendar; files/uploads/download/documents; course/student_/dashboard -> enrolled or finished (finished when a numeric id matches a completed course learned from `/user/completed/`); everything else -> other. The enum is the priority: `CAT_ENROLLED=0`, messages, notifications, todo, calendar, files, finished, other.
- `enqueue_locked` strips the fragment, accepts https only, requires an allowed host, and blocks logout/sign-out/delete/auth paths, `select_language` and `/account/configure`. It caps the seen set at 100000, canonicalizes the URL (drops `section_id` and `excalibur-click` query parameters), dedupes by 64-bit FNV-1a hash in `seen`, then pushes the task.
- Fetching: one `SoupSession` per worker (30 s timeout, cookie-jar feature removed). `apply_cookie_header` runs on `starting` and, with libsoup >= 3.4, on `restarted` after redirects: it removes any Cookie header and only adds one for an https URI on an allowed host. The response is classified: final URL on a Microsoft login page or containing `/log_in` -> session-expired stop reason; transport error -> logged; 429/503 -> rate limited; other non-200 -> logged; 200 -> streamed with a cap.
- Read caps: 32 MB for markup, JSON, CSS and JavaScript; for everything else `large_files ? 64 MB : 10 MB`. The cap is also `MIN`'d with the store limit. A declared Content-Length over the cap is skipped before reading; the body is read in 64 KiB chunks and discarded if it would exceed the cap. Per-type toggles (`should_cache_category`) skip by MIME/category.
- After a successful `offline_store_put`, the page counts as cached and links are extracted with the regexes for `href|src|action|data-src` and CSS `url(...)`, resolved against the final URL (after redirects), then enqueued. Completed course ids are learned from `/user/completed/` pages.
- A URL already in the store is not fetched again: `walk_cached` re-reads it and extracts links, so a resumed crawl still follows pages reachable only through cached pages.
- Throttling: 750 ms after every processed request; 30 s backoff on 429/503 with at most 3 retries per task; 5 s pause poll while Wi-Fi-only mode has no Wi-Fi/wired link (`site_has_wifi_or_wired` reads `/sys/class/net/*`: wireless or `phy80211` present, or ARPHRD_ETHER type 1; missing sysfs means "allow") or while offline; 500 ms `take_task` poll while another worker has a fetch in flight.
- Hard limits: `CRAWL_MAX_PAGES` 20000 cached pages stops the crawl; `CRAWL_MAX_SEEN` 100000 seen URLs silently drops new links.
- Stop: `site_crawler_stop` clears `running` and broadcasts, waking sleeps and queue waits. The last worker calls `finish_crawl`, which chooses a reason (`stop_reason`, "Finished" when queue and in-flight are empty, "Page limit reached", or "Stopped") and invokes the listener.
- Listener callbacks run on worker threads. `main.c`'s `crawler_progress`/`crawler_finished` only copy the data and `g_idle_add` it; the idle handlers update the status line only if `crawl_generation` still matches. Progress is throttled to one report per second unless 5 new pages were cached or the paused state changed.
- `site_crawler_prune_queue` only sets `prune_seq` to the current task sequence; workers re-check tasks with `seq <= prune_seq` against current settings when they pop them, so the GTK thread never walks the heap and the check stops once the old queue is drained.

### 5.4 Serving from cache / offline fallback

- Because WebKitGTK 4.1 cannot intercept requests, the offline store is used for the main-frame fallback and for menu/status accounting; normal browsing is served by WebKit's own persistent HTTP cache in the cache directory.
- `on_load_failed` ignores cancelled loads (`WEBKIT_NETWORK_ERROR_CANCELLED`, `G_IO_ERROR_CANCELLED`) - no fallback, no bar. Otherwise `try_offline_fallback(failing_uri)` runs:
  1. only for http(s) URIs;
  2. not for the same URI already tried (`offline_fallback_uri`);
  3. `offline_store_mime_of` must contain `html` or `xml`;
  4. `offline_store_read` must return bytes;
  5. the bytes are written to `<data>/offline-render/offline-page.html` and that `file://` URI is loaded.
- The navigation policy allows exactly that file (path comparison, not a prefix, so `.../offline-render/../../anything` is rejected).
- If no fallback is possible, the warning info bar ("You're offline and this page isn't cached yet...") is shown with Retry and Dismiss. Retry reloads; the bar is hidden on the next finished load. The default WebKit error page is suppressed (the handler returns TRUE).
- The fallback document's subresources are not rewritten to cached copies, so it can render without its CSS, images or JS.
- The back/forward page cache and the persistent HTTP cache cover ordinary revisits; the offline store does not.

## 6. Offline store

`offline_store.h` documents the format; the implementation is `offline_store.c`.

- Files: `<data>/offline-cache/index.tsv` plus payload files named by the SHA1 of the stored bytes (content-addressed, so identical content is stored once and shared).
- Index line: `url \t file \t mime \t time \t size \t keepClass [\t encoding]`. `time` is epoch milliseconds; `size` is the plain payload size and also the decompression bound. Encoding: 0 raw, 1 legacy compressed (gzip, zlib or raw deflate), 2 zstd with the eLMS dictionary; a missing column means 0. A trailing `\r` from a CRLF index is stripped. Last line per URL wins; an empty file field is a tombstone.
- Lazy loading: `offline_store_new` only sets fields and loads the dictionary. The first operation runs `ensure_loaded_locked`: parse the index, skip malformed lines, track `total_size`, count file references only after the whole parse, validate each final entry's file (exists; for code 1 a non-empty file, since raw deflate has no magic; zstd magic for code 2; exact file size when raw), drop invalid entries, compact, then sweep unreferenced files (temp files younger than one hour are kept).
- Content-addressing and references: `file_refs` counts URLs per payload file; `file_unref_locked` unlinks a file only when its last reference goes away.
- Put: a plain payload larger than the whole limit is rejected. The payload write happens outside the lock (`puts_in_flight` guards the directory sweep). Textual MIME types are compressed: zstd with the dictionary at level 19 when it makes the payload smaller, otherwise gzip when zstd failed and gzip is smaller, otherwise raw. The file is written to a temp name and renamed under the lock, an index line is appended, eviction runs, and the index is compacted every 256 appends. The return value says whether the entry survived its own eviction pass.
- Read: the fd is opened and encoding/size copied under the lock; reading and decompression happen outside it. The open fd keeps the content alive even if the name is unlinked meanwhile, because payload files are never modified in place. Code-1 output is bounded by the index size; zstd additionally requires the frame content size to equal it. A code-1 payload is sniffed for gzip/zlib headers and retried as headerless raw deflate when the wrapped attempt fails (raw deflate has no magic and can look like a wrapper). The caller owns the returned `GBytes`.
- Eviction order: entries past the 30-day TTL (`OFFLINE_STORE_TTL_MS`) first regardless of class, then lowest keep class, then oldest time, then URL. Nothing is deleted on a timer - TTL only reorders. A fast path scans for one victim (up to 4 evictions); bulk cases sort the whole index once. Each eviction appends a tombstone so a reload cannot resurrect an entry whose payload is still shared.
- Keep classes come from crawler categories: enrolled 7, messages 6, notifications 5, todo 4, calendar 3, files 2, other 1, finished 0. Account demotion sets -1.
- Limit: `offline_store_new` uses 500 MB when the limit is <= 0; `offline_store_set_limit` clamps <= 0 to 1 byte and evicts/compacts immediately.
- `offline_store_visit_entries` and the `offline_store_remove_matching` filter run with the store locked: callbacks must be quick and must not call back into the store. `remove_matching` returns the freed plain bytes and compacts when anything matched.
- `offline_store_demote_all` rewrites every keep class and compacts to persist it. `offline_store_clear` unlinks every referenced payload once through `file_refs`, empties the index, unlinks `index.tsv`, and sweeps leftovers (skipped while a put is in flight).
- Dictionary lookup: `$STI_ELMS_DICT` if it is a regular file, then `/usr/share/sti-elms/elms-dict.zstd`, `/usr/local/share/sti-elms/elms-dict.zstd`, `/app/share/sti-elms/elms-dict.zstd` (Flatpak). An explicitly empty `$STI_ELMS_DICT` disables the dictionary entirely - that is how `make check` runs the gzip-fallback test even on a machine with the app installed - while a non-empty value that is not a readable file logs a warning and falls through to the installed paths. Both CDict and DDict must be created, otherwise the store keeps gzip. They are immutable and shared; each thread reuses its own `ZSTD_CCtx`/`ZSTD_DCtx` in `GPrivate` (freed at thread exit), because a level-19 context allocates a multi-MB workspace.
- Ownership: `offline_store_ref`/`offline_store_free` use `g_atomic_ref_count`; the store is destroyed by the last reference. The UI, every crawler and the delete/clear workers each hold one.

## 7. Settings and menu surface

`settings.conf` (in the data directory) is `key=value` per line, parsed once at init by splitting on `=` and stripping whitespace; duplicate keys end up as the last value.

- `settings_get_bool` treats only the literal `true` as true, and returns the fallback when the key is missing.
- `settings_get_int` parses strictly with `g_ascii_strtoll` (fallback on trailing garbage) and clamps the result into the `gint` range, so a hand-edited huge value cannot wrap negative.
- `settings_get_string` returns a newly allocated copy, because a value can be replaced from another thread.
- Every setter rewrites the whole file (`settings_save_locked`) while holding `settings_lock`.

Known keys and defaults: `cache_first` (false), `block_images` (false), `auto_crawl` (false), `wifi_only` (true), `debug_log` (false), `cache_limit_mb` (500), `last_user_id` (""), plus the sixteen cache toggles `cache_enrolled`, `cache_finished`, `cache_messages`, `cache_notifications`, `cache_todo`, `cache_calendar`, `cache_files`, `cache_other_pages`, `cache_images`, `cache_styles`, `cache_scripts`, `cache_docs`, `cache_pdf`, `cache_video`, `cache_audio`, `cache_large_files`. All default on except `cache_finished` and `cache_video` (`site_crawler_default_for`).

Menu (built in `build_menu`, rebuilt with the window; `sync_menu_checks` runs on every `show` and refreshes checks and labels):

| Item | Callback | Effect |
| --- | --- | --- |
| Refresh | `on_menu_refresh` | Reloads the view |
| Cache site | `on_menu_cache_site` | Login gate, then start a crawl |
| Stop caching | `on_menu_stop_caching` | Stops the crawler (sensitive only while running) |
| Cache-first | `on_menu_cache_first` | Persists `cache_first`, applies the cache model |
| Data saver | `on_menu_data_saver` | Persists `block_images`, applies it, reloads |
| Auto-crawl | `on_menu_auto_crawl` | Persists `auto_crawl`; enabling starts a crawl now if none runs |
| Wi-Fi Cache only | `on_menu_wifi_only` | Persists `wifi_only` for the next crawl start |
| What to cache | `on_menu_cache_item` per type | Persists the toggle, prunes the queue; unchecking a non-empty type offers Delete/Keep |
| Cache limit... | `on_menu_cache_limit` | Dialog 100-8000 MB (step 100), calls `offline_store_set_limit` |
| Clear cache | `on_menu_clear_cache` | Clears the store on a worker, clears WebKit caches, reloads |
| Debug logging | `on_menu_debug_logging` | Persists `debug_log`, enables/disables the log; disabling clears the buffer |
| Debug log... | `on_menu_debug_log` | Shows the 300-line dump plus state/settings; can save to a file |

`syncing_menu` suppresses callbacks while checks are set programmatically. Per-type labels are suffixed with current usage ("Video (312.4 MB)") by walking the index. Deleting a cached type runs `delete_matching_worker` on a `cache-delete` thread with its own store reference; clearing runs `clear_store_worker` on a `cache-clear` thread, also with its own reference, and reports through idles.

## 8. Concurrency, limits and performance

Threads: the GTK main thread; 1-2 crawler workers per crawler; short-lived `cache-delete` and `cache-clear` workers.

| Lock | Protects |
| --- | --- |
| `OfflineStore::lock` | `index`, `file_refs`, `total_size`, `max_bytes`, `loaded`, `appends_since_compact`, `puts_in_flight` (the dictionary pointers are immutable after creation) |
| `SiteCrawler::lock` + `cond` | Queue, `seen`, `completed_ids`, counters, `running`, `stop_reason`, `workers_left`, `sequence`/`prune_seq` |
| `AppState::cookie_lock` | The `SoupCookie*` snapshot read by crawler workers through `crawler_cookie_provider` |
| `settings_lock` | Settings hash table and file writes |
| `debug_lock` | The 300-line log queue |

Atomic refcounts (`OfflineStore::ref_count`, `SiteCrawler::ref_count`) replace locks for lifetime management.

Ownership rules:

- `offline_store_put` does not consume the caller's `GBytes`; `offline_store_read` returns a caller-owned `GBytes`.
- `offline_store_mime_of`, `settings_get_string` and `crawler_cookie_provider` return `g_malloc`'d strings the caller frees.
- An `OfflineEntry` owns its `file` and `mime`; payload files are owned through `file_refs`.
- Each crawler worker holds a crawler reference and the crawler holds a store reference; the UI holds one reference to each.
- Async callbacks guard against a destroyed window by re-checking `app.window` (and `theme_generation`/`crawl_generation` for stale results).

Deadlock-avoidance patterns: payload writes, reads and decompression run outside the store lock; the crawler never calls its listener while holding its lock (`report_progress` computes under the lock and invokes after unlocking; `finish_crawl` unlocks first); visitor/filter callbacks are documented as non-reentrant; the settings lock is held while writing the file, so setters are short but do disk I/O.

Concrete limits:

| Limit | Value |
| --- | --- |
| Crawl pages | 20000 |
| Seen URLs | 100000 |
| Markup/JSON/CSS/JS read cap | 32 MB |
| Other content cap | 64 MB with large files, else 10 MB |
| Request delay | 750 ms |
| Rate-limit backoff / retries | 30 s / 3 |
| Pause poll | 5 s |
| Idle queue poll | 500 ms |
| HTTP timeout | 30 s |
| Debug log | 300 lines |
| Index compaction | 256 appended lines |
| Stale temp file age | 1 hour |
| Entry TTL | 30 days (eviction ordering only) |
| Cache limit | 100-8000 MB in the UI, default 500 MB |

Performance choices worth preserving: content-hash dedupe, per-thread zstd contexts, streaming body caps, fast-path eviction, lazy index load, cookie refresh at most every 30 s, and compression only when the result is smaller. The menu usage aggregation does walk the entire index under the store lock on every menu open, which is the main UI cost on a very large cache.

## 9. Build, test and CI

Dependency installation and the basic commands are in `linux/PLATFORM_GUIDE.md`. Makefile targets:

- `all` (default): builds `sti-elms`.
- `check-deps`: version checks; it is an order-only prerequisite of the link, so it runs first without forcing an LTO relink every time.
- `check`: builds `tests/.check/store_stress` and `store_threads` with `CHECK_CFLAGS` (default `-O1 -g -Wall -Wextra -Wno-unused-parameter`), runs the stress test over seeds 1-3 (2000 ops, 2 rounds), one gzip-fallback run with `STI_ELMS_DICT=` (empty disables the dictionary), the threaded test (4 threads, 2000 ops) and the GUI smoke test. Override with `CHECK_FIRST_SEED`, `CHECK_LAST_SEED`, `CHECK_OPS`, `CHECK_ROUNDS`, `CHECK_THREADS`, `CHECK_CFLAGS`.
- `clean`: removes the binary and `tests/.check`.
- `install`: binary, desktop file, icon and dictionary.

Tests:

- `tests/store_stress.c` is a model-checked stress test of the store: put/update/evict/reload/clear plus remove-matching, entry visits, TTL ordering, legacy 6-column, code-1 (gzip/zlib/raw deflate) and CRLF indexes, compression/dedupe, tombstones after eviction, demotion, and index compaction. It is not part of the default build.
- `tests/store_threads.c` runs concurrent put/read/has/set_limit/clear on private URLs plus a few shared ones, with a barrier periodically cross-checking count, bytes, content and MIME against per-thread models.
- `tests/run_stress.sh <binary> <first> <last> <ops> <rounds> <log>` runs one seed per invocation and exits non-zero if any seed failed.
- `tests/gui_smoke.sh` needs `xvfb-run`, `dbus-run-session`, `xwininfo`, `pgrep`/`pkill`, `ps`, `setsid` (util-linux) and `timeout` (coreutils), plus a built `./sti-elms`. It uses a private HOME and Xvfb display, runs the app for 10 s in its own session, expects the timeout wrapper to report 124 (app survived), asserts "STI eLMS" is in the window tree, prints stderr, and kills only leftovers belonging to the app's own session.
- ASan/UBSan builds are documented in `linux/PLATFORM_GUIDE.md`. ThreadSanitizer is not useful with stock GLib: it cannot see GLib's futex-based `GMutex` and reports false races.

Packaging: `packaging/linux/build-deb.sh <version> <binary>` stages `/usr/bin/sti-elms`, the desktop file, icon and dictionary, and writes a `sti-elms_<version>_<arch>.deb` whose Depends are GLib >= 2.74, GTK >= 3.24, WebKitGTK 4.1 >= 2.40, libsoup >= 3.4 and libzstd. `packaging/linux/ph.sti.elmscache.yml` is the Flatpak manifest (runtime `org.gnome.Platform` 46): it builds `make -C linux` and installs the binary, desktop file, icon and dictionary under `/app`; finish args include network, IPC, Wayland/X11, PulseAudio, DRI, `xdg-download` and notifications.

CI: `.github/workflows/build-release.yml` has a `linux` matrix on `ubuntu-latest` (x64) and `ubuntu-24.04-arm` (ARM64) that installs the GTK/WebKitGTK/libsoup/zstd dev packages plus the GUI-test tools, runs `make -C linux check`, then builds the `.deb` with `packaging/linux/build-deb.sh`; a `flatpak` matrix on the same runners builds x86_64 and aarch64 bundles from `packaging/linux/ph.sti.elmscache.yml`. `make check` is therefore the CI gate as well as the local one.

## 10. Common maintenance tasks

1. **Change which hosts stay in-app**: edit `INTERNAL_SUFFIXES` in `main.c`. Crawling policy is separate (`host_allowed` in `site_crawler.c`) and only ever covers `*.sti.edu`.
2. **Add or remove a cache type**: `CACHE_ITEMS` in `main.c`, then `CrawlConfig`, `crawl_config_from_settings`, `should_cache_category` and `site_crawler_default_for` in `site_crawler.c`. Add a keep class only if it is a new crawl category.
3. **Change crawl priority or retention**: the category enum, `category_of_locked`, and `keep_class_of` in `site_crawler.c`.
4. **Tune the crawler**: the `CRAWL_*` defines at the top of `site_crawler.c`.
5. **Change the store format**: add an encoding code, keep readers for 0/1/2, update validation in `ensure_loaded_locked`, the append/compact format strings, and the tests. Old indexes must keep loading.
6. **Change eviction**: `candidate_compare` and `evict_if_needed_locked`; `store_stress` covers TTL ordering, keep classes, tombstones and shared payloads.
7. **Update the compression dictionary**: replace `assets/elms-dict.zstd`; the Makefile picks it up via `realpath`, packaging installs it, and `STI_ELMS_DICT` overrides it at runtime.
8. **Menu/UI change**: `build_menu` + `sync_menu_checks` + the callback, keeping the `syncing_menu` guard.
9. **Theme change**: `PAGE_THEME_SCRIPT` (page side, including scrollbars) and `apply_chrome_theme` (GTK side).
10. **Debugging**: enable Debug logging - lines go to stderr and into the 300-line buffer shown by Debug log... (turning it off clears the buffer). Add `debug_log_d/w/e` calls; when disabled they return before formatting.
11. **Sanitizer run**: build `store_stress`/`store_threads` with `-fsanitize=address,undefined` and run a few seeds.
12. **Version/packaging bump**: pass the version to `build-deb.sh`; adjust the Flatpak runtime in the manifest if required.

## 11. Gotchas and known limitations

- No request interception: the offline store cannot serve subresources; the fallback is a `file://` page whose links point at the network again.
- WebKitGTK 4.1 is required. The Flatpak manifest itself warns that the pinned GNOME SDK may stop carrying `webkit2gtk-4.1`, in which case an older runtime or a GTK4/WebKitGTK 6 port is needed.
- libsoup < 3.4 leaks the Cookie header to redirect targets. The code checks for the `restarted` signal at runtime but can only log when it is missing; `check-deps` and the .deb enforce 3.4.
- Session detection is heuristic (cookie-name substrings) and the snapshot can be 30 s stale. `auto_crawl_started` is set before the login gate, so a rejected auto-crawl attempt is not retried until a logout resets it (appears to be by design as a once-per-login trigger).
- Session-expiry detection is URL-based: a redirect off `sti.edu` to a non-login host is not stored but does not stop the crawl.
- After 3 rate-limit retries a URL is dropped silently (debug log only).
- `CRAWL_MAX_SEEN` is global and silent: once 100000 canonical URLs were enqueued, new links are ignored even if the page limit is far away.
- TTL is not a timer: 30-day-old entries stay on disk until space is needed.
- `offline_store_put` returning FALSE can mean "rejected" or "stored but immediately evicted"; the crawler only counts TRUE.
- Menu usage labels walk the whole index under the store lock each time the menu opens; a huge cache makes that visible.
- Code-2 (zstd) entries are only readable while the dictionary is present; legacy code-1 entries stay readable either way. The dictionary is fixed at store creation.
- With a dictionary loaded, gzip is never tried when zstd succeeds but does not shrink the payload - the payload is stored raw instead.
- Settings are global and `settings_init` only ever initializes once; every setter rewrites the whole file.
- `AppState app` is a single global: one window per process, and a second activation only presents it.
- Without a D-Bus session bus, `GApplication` never activates under Xvfb (noted in `gui_smoke.sh`), which is why the smoke test uses `dbus-run-session`.
- Popups are hidden helper views folded into the main view; each new `window.open()` destroys the previous popup.
- The open-failure dialog uses a nested loop; `open_failure_active` plus `app.window == parent` checks keep late responses away from destroyed widgets.
- A crashed web process is reported, not restarted automatically; the user must press Reload.
- Only http, https, mailto, tel and sms are handed to the system; `file:`, `javascript:` and other schemes from page content are ignored.
- Downloads never overwrite: `allow_overwrite` is FALSE and names are uniquified; the uniquifier is bounded at 9999 candidates.
- `index.tsv` is append-only between compactions, so it can be much larger than the live entry count; tombstones must be honored by any future loader or shared payloads will resurrect evicted URLs.
