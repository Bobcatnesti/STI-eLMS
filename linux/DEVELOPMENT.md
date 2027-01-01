[← Back to README](../README.md)

# Linux code guide

C, GTK3, WebKitGTK 4.1, libsoup 3, GLib, zlib, zstd. App id `ph.sti.elmscache`, binary `sti-elms`, one `GtkApplicationWindow` (toolbar, WebView, offline bar, status line). Build/usage: [PLATFORM_GUIDE.md](PLATFORM_GUIDE.md). Shared design/store format: [../ARCHITECTURE.md](../ARCHITECTURE.md).

Key constraint: no request interception in WebKitGTK 4.1, so offline serving is best-effort: only a failed main-frame HTML/XML navigation renders the cached copy via `file://`; subresources not rewritten. Normal browsing uses WebKit's HTTP cache.

## 1. Layout

| Path | Role |
| --- | --- |
| `src/main.c` | GTK app: window, menu, cookies, crawl orchestration, fallback, downloads, theme |
| `src/offline_store.{c,h}` | Thread-safe TSV index + content-addressed payloads |
| `src/site_crawler.{c,h}` | Priority-queue multithreaded crawler |
| `src/settings.{c,h}` | Locked key=value prefs |
| `src/debug_log.{c,h}` | 300-line log, stderr when enabled |
| `src/update_checker.{c,h}` | GitHub release check + notification |
| `data/` | `.desktop`, icon |
| `tests/` | `store_stress.c`, `store_threads.c`, `run_stress.sh`, `gui_smoke.sh` |
| `../packaging/linux/` | `build-deb.sh`, `ph.sti.elmscache.yml` (Flatpak) |

Makefile: `PKGS := gtk+-3.0 webkit2gtk-4.1 libsoup-3.0`; flags `-O3 -flto -DNDEBUG -Wall -Wextra -Wno-unused-parameter -fdata-sections -ffunction-sections`, link `-flto -Wl,--gc-sections -Wl,-O1 -Wl,--as-needed -Wl,-s -lz -lzstd`; `SRC := src/main.c src/settings.c src/debug_log.c src/offline_store.c src/site_crawler.c src/update_checker.c`; `APP_VERSION ?= 0.0.0-dev` -> `-DSTI_ELMS_VERSION` (not a prerequisite: `make clean` after changing it); `PREFIX ?= /usr/local`; `ELMS_DICT := $(realpath ../assets/elms-dict.zstd)` (empty if absent -> gzip). `make install`: `$(PREFIX)/bin/sti-elms`, desktop/icon under `share`, dictionary in `share/sti-elms/`.

## 2. State

- `AppState app` (file-static, main.c): `store`, `crawler`, `web_view`, `popup`, `context`, `data_manager`, menu items, `offline_fallback_uri`, `offline_render_dir`, `last_sti_uri`, `cookies` (guarded by `cookie_lock`), `pending_crawl_starts`, `crawl_generation`, `theme_generation`, `auto_crawl_started`, `syncing_menu`, `popup_folding`.
- API: `offline_store_{new,ref,free,put,read,mime_of,set_limit,demote_all,remove_matching,visit_entries,clear}` (format documented in `offline_store.h`); unref via `file_unref_locked`. Settings: `settings_get_{bool,int,string}`, `settings_save_locked`. Also `debug_log_set_enabled`, `site_crawler_stop`, `report_progress`.
- `OfflineStore` (opaque): `GMutex lock`, atomic `ref_count`, `dir`, `index_path`, `index` (URL -> `OfflineEntry{file,mime,time,size,keep_class,encoding}`), `file_refs`, `total_size`, `max_bytes`, `loaded`, `appends_since_compact`, `puts_in_flight`, immutable `ZSTD_CDict`/`DDict`.
- `SiteCrawler`: store ref, `start_url`, `user_agent`, `cookie_provider`, `require_wifi`, listener copy, atomic `ref_count`, `lock`+`cond`, binary-heap `TaskHeap`, `seen` (64-bit), `completed_ids`, `cached`/`in_flight`/`processed`/`workers_left`, `running`, `stop_reason`, `sequence`, `prune_seq`, compiled `GRegex`es.
- Settings: global `settings_lock`, `settings_values`, `settings_path`; `settings_init` once (static flag).
- Debug log: `debug_lock`, `GQueue debug_lines`, atomic `debug_enabled`, `DEBUG_LOG_MAX_LINES` 300; cleared only on enabled->disabled.

## 3. Lifecycle

`main()`: init `cookie_lock`, `GtkApplication` (`G_APPLICATION_DEFAULT_FLAGS`), `activate` -> `on_activate`:

1. Existing window -> present only.
2. Disable GTK animations; screen-level `GtkCssProvider` (`chrome_css`).
3. Create data/cache dirs `STIeLMSCache` (0700).
4. `settings_init`, debug log, `OfflineStore` (`cache_limit_mb`, 500), `offline_render_dir=<data>/offline-render`.
5. `WebKitWebsiteDataManager` + `WebKitWebContext`; failure -> `report_engine_unavailable()`, quit (no NULL deref).
6. WebView: JS, local storage/db, page cache; no smooth scrolling; media needs gesture.
7. Signals: `decide-policy`, `create`, `load-failed`, `load-changed`, `web-process-terminated`, `download-started`.
8. Message handler `stielmsTheme`; inject `THEME_WATCH_SCRIPT` at document start (top frames).
9. 900x800 window "STI eLMS", apply settings, load home.

`on_window_destroy`: destroy popup, NULL widget pointers, remove CSS, bump `theme_generation`, stop/unref crawler, drop store ref, free URIs, free cookies under lock, clear context/data manager.

`main()` also calls `update_checker_register` before `g_application_run`, `update_checker_shutdown` after.

Update check (`update_checker.c`): on launch and every 12 h, `GET api.github.com/repos/Bobcatnesti/STI-eLMS/releases/latest` (own `SoupSession`, async); compares numbers in `tag_name` with `STI_ELMS_VERSION` (dev build sees any release as newer). `GNotification` once per tag (stored in `<config>/STIeLMSCache/last-update-notified`); click = `app.open-release` -> release page in browser. No install, no menu item.

## 4. Login, navigation

- `INTERNAL_SUFFIXES`: `sti.edu`, `neolms.com`, `microsoftonline.com`, `microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`, `msauth.net`, `msftauth.net`, `windows.net`.
- Cookie snapshot: on finished load, >= 30 s after `last_cookie_us`, `refresh_cookies(HOME_URL)`; `on_cookies_fetched` stores `SoupCookie`s under `cookie_lock` (not a header, so filtering is per host); failure keeps old. `crawler_cookie_provider` (worker) matches with `cookie_matches_host` (`.sti.edu` covers subdomains; empty domain = host-only), joins `name=value` with `"; "`, or NULL.
- Auto-crawl: finished load containing `user_dashboard`, `!auto_crawl_started`, `auto_crawl` -> set flag, `request_cookies_then_start_crawl(wifi_only)`.
- Login gate (`on_login_checked`, fail-closed): JS `a[href="/log_in/form"]` -> `loggedout`/`loggedin`; error/NULL -> "Login check failed - not caching". URI must pass `uri_is_logged_in_elms` (`sti.edu`/subdomain; host lacks `login`/`microsoftonline`, path lacks `/log_in`, `/login`). Then `pending_crawl_starts++`, refresh cookies; at 0, `start_crawl_now` only if `cookies_have_session` (name contains `sess`/`auth`/`token`/`login` or equals `jwt`/`sid`) else "No session cookie - log in to eLMS first".
- Finished load on `/log_in` or `login.microsoftonline`: stop crawler, reset `auto_crawl_started`, "Logged out - caching stopped".
- Dashboard `check_account_switch`: regex `/user/(show|information|enrolled|completed)/(\d+)` on `innerHTML`; id != `last_user_id` -> `demote_all(-1)`, update setting.
- `on_decide_policy` (`NAVIGATION_ACTION`, `NEW_WINDOW_ACTION`): allow `is_offline_render_uri` (exact path, rejects traversal) and `is_internal_uri` (http(s) internal host, `about:blank`, NULL); else `open_external` + ignore.
- `open_external`: only http/https/mailto/tel/sms (`is_safe_external_scheme`; `file:`/`javascript:` ignored). Failure -> one modal (`open_failure_active`): Close, Copy link, Open inside the app (web).
- Popups: `on_create` hidden related view; `on_popup_decide_policy` folds internal URI into main (else external), ignores; `on_popup_load_changed` folds committed/finished; `on_popup_map` hides; `destroy_popup` (each new popup destroys the previous).
- Downloads (`on_download_started`): `allow_overwrite` FALSE; `unique_download_path` in Downloads/home, `name (n).ext` (max 9999); status reports.
- Cache-first: `WEBKIT_CACHE_MODEL_WEB_BROWSER` <-> `DOCUMENT_VIEWER` (`apply_web_settings`); data saver: `auto_load_images` + reload.
- `on_web_process_terminated`: Close/Reload dialog (one, `engine_dialog_active`); no auto-restart.
- Theme: `probe_page_theme` runs `PAGE_THEME_SCRIPT` (luminance `(0.299R+0.587G+0.114B)/255` < 0.5 = dark; `stielms-scrollbar` style); `apply_chrome_theme` sets `gtk-application-prefer-dark-theme` + CSS; `THEME_WATCH_SCRIPT` MutationObserver (150 ms debounce) -> `on_theme_message` re-probes; stale `theme_generation` dropped.

## 5. Crawling

- `start_crawl_now(require_wifi)`: refuse if running; need `site_has_internet()`; drop old crawler; seed = current URI if `site_crawler_url_allowed`, else `last_sti_uri`, else home; WebKit UA; `crawl_generation++` as listener `user_data`.
- Scope: `sti.edu`/`*.sti.edu` only (NeoLMS hosts browsable, not crawled).
- `site_crawler_start`: ignored while `workers_left > 0`; `worker_count` = 1 if `g_get_num_processors() <= 2` else 2; each worker holds a ref.
- `CrawlTask{url,priority,seq,attempts}` heap by priority then seq. `category_of_locked` (path): inbox/message -> messages; notification; to_do/todo; calendar; files/uploads/download/documents; course/student_/dashboard -> enrolled or finished (numeric id in completed set from `/user/completed/`); else other. Enum: `CAT_ENROLLED=0`, messages, notifications, todo, calendar, files, finished, other.
- `enqueue_locked`: strip fragment, https, allowed host; block logout/sign-out/delete/auth, `select_language`, `/account/configure`; cap seen 100000; drop `section_id`, `excalibur-click`; dedupe FNV-1a 64.
- Fetch: per-worker `SoupSession` (30 s, no cookie jar); `apply_cookie_header` on `starting` and `restarted` (3.4+): remove Cookie, re-add only for https allowed host. Final URL Microsoft login or `/log_in` -> session-expired stop; transport error/non-200 logged; 429/503 rate-limited.
- Caps: markup/JSON/CSS/JS 32 MB; other 10 MB, or 64 MB with `large_files`; also `MIN` store limit. Oversized Content-Length skipped pre-read; 64 KiB chunks, discard if exceeding. `should_cache_category` filters by MIME/category.
- After successful put: count cached, extract `href|src|action|data-src` and `url(...)`, resolve against final URL, enqueue; learn completed ids.
- Cached URL: `walk_cached` re-reads and extracts links (resume follows them).
- Throttle: 750 ms per request; 30 s backoff, max 3 retries then silent drop (debug log); 5 s pause poll when no Wi-Fi/wired (`site_has_wifi_or_wired`: `/sys/class/net/*` wireless/`phy80211` or ARPHRD_ETHER type 1; no sysfs = allow) or offline; `take_task` 500 ms poll.
- Limits: `CRAWL_MAX_PAGES` 20000 stops; `CRAWL_MAX_SEEN` 100000 silently drops.
- Stop: clear `running`, broadcast; last worker `finish_crawl`: `stop_reason`/"Finished"/"Page limit reached"/"Stopped".
- Listener runs on workers; `crawler_progress`/`finished` copy + `g_idle_add`; idle updates only if `crawl_generation` matches; progress 1/s unless +5 pages or pause change.
- `site_crawler_prune_queue` sets `prune_seq`; workers recheck `seq <= prune_seq` on pop (GTK thread never walks heap).

## 6. Fallback

`on_load_failed`: ignore cancellations (`WEBKIT_NETWORK_ERROR_CANCELLED`, `G_IO_ERROR_CANCELLED`). `try_offline_fallback`: http(s); not same URI twice (`offline_fallback_uri`); `offline_store_mime_of` contains `html`/`xml`; `offline_store_read` -> write `offline-page.html`, load `file://`. Else warning bar "You're offline and this page isn't cached yet..." (Retry reloads, Dismiss; hidden on next load). Returns TRUE (no WebKit error page).

## 7. Offline store

- `<data>/offline-cache/index.tsv` + SHA-1-named payloads. Line: `url \t file \t mime \t time(epoch ms) \t size(plain, decompression bound) \t keepClass [\t encoding]`; encoding 0 raw / 1 legacy (gzip, zlib, raw deflate) / 2 zstd-dict, missing = 0; trailing `\r` stripped; last line per URL wins; empty file = tombstone. Append-only between compactions (every 256 appends): loaders must honor tombstones or evicted URLs resurrect.
- Lazy `ensure_loaded_locked`: skip malformed; count refs after full parse; validate (file exists; code 1 non-empty; code 2 zstd magic; raw exact size); compact; sweep unreferenced (temps < 1 h kept).
- Put: reject > limit; write outside lock (`puts_in_flight` guards sweep); textual: zstd-19+dict if smaller, else gzip if zstd failed and smaller, else raw (never gzip when zstd succeeds but doesn't shrink); temp+rename, append, evict. Returns FALSE if rejected or immediately evicted (crawler counts TRUE only).
- Read: fd + encoding/size under lock, read/decompress outside (payloads immutable, unlink-safe). Code 1 bounded by size; zstd frame content size must match; code 1 sniffs gzip/zlib, retries raw deflate. Caller owns `GBytes`. Code 2 unreadable without dictionary; dictionary fixed at store creation.
- Eviction: TTL (`OFFLINE_STORE_TTL_MS` 30 days) first, then keep class, time, URL; fast path single-victim (<= 4 evictions), bulk sorts once; tombstone per eviction. TTL only reorders: nothing is deleted on a timer, expired entries stay until space is needed.
- Keep classes: enrolled 7, messages 6, notifications 5, todo 4, calendar 3, files 2, other 1, finished 0; demoted -1.
- Limit: <= 0 at `new` -> 500 MB; `set_limit` clamps <= 0 to 1 byte, evicts/compacts.
- `visit_entries`, `remove_matching` run locked (quick, non-reentrant); `remove_matching` returns freed plain bytes. `demote_all` compacts. `clear` unlinks payloads via `file_refs`, removes `index.tsv`, sweeps (not while put in flight).
- Dictionary: `$STI_ELMS_DICT` regular file -> `/usr/share`, `/usr/local/share`, `/app/share` `sti-elms/elms-dict.zstd`. Empty var disables (used by `make check`); non-readable value warns, falls through. CDict and DDict both required else gzip; per-thread `ZSTD_CCtx`/`DCtx` in `GPrivate` freed at thread exit (level 19 = multi-MB workspace).
- Refcounted (`g_atomic_ref_count`): UI, each crawler, delete/clear workers.

## 8. Settings and menu

`settings.conf`: `key=value`, split on `=`, stripped, last wins. `get_bool`: only literal `true`; `get_int`: strict `g_ascii_strtoll` (fallback on garbage), clamped to `gint`; `get_string` returns copy. Setters rewrite whole file under lock. Defaults: `cache_first`/`block_images`/`auto_crawl`/`debug_log` false, `wifi_only` true, `cache_limit_mb` 500, `last_user_id` "", 16 `cache_*` true except `cache_finished`, `cache_video` (`site_crawler_default_for`).

Menu (`build_menu`; `sync_menu_checks` on `show`; `syncing_menu` suppresses callbacks), callbacks `on_menu_<name>`: `refresh`; `cache_site` (login gate); `stop_caching` (sensitive while running); `cache_first`; `data_saver` (reload); `auto_crawl` (starts if idle); `wifi_only` (next start); `cache_item` (persist, prune queue, Delete/Keep); `cache_limit` (100-8000 MB step 100, `set_limit`); `clear_cache` (`cache-clear` thread `clear_store_worker`, clear WebKit cache, reload); `debug_logging`; `debug_log` (dump + state, save). Delete uses `cache-delete` thread `delete_matching_worker`; both hold own store ref. Usage labels walk whole index under lock per menu open (main UI cost on huge cache).

Keep for perf: content-hash dedupe, per-thread zstd contexts, streaming body caps, fast-path eviction, lazy index load, cookie refresh <= 1 per 30 s, compress only if smaller.

## 9. Concurrency, build, test, CI

Threads: GTK main, 1-2 workers per crawler, `cache-delete`, `cache-clear`.

| Lock | Protects |
| --- | --- |
| `OfflineStore::lock` | index, refs, sizes, load/compaction/put state |
| `SiteCrawler::lock`+`cond` | queue, seen, completed ids, counters, running, stop reason, sequence |
| `cookie_lock` | cookie snapshot |
| `settings_lock` | table + file writes (disk I/O) |
| `debug_lock` | log queue |

- `put` doesn't consume `GBytes`; `read` returns owned. `mime_of`, `settings_get_string`, cookie provider return `g_malloc` strings. Async callbacks recheck `app.window` + generations.
- Store I/O and (de)compression outside lock; listener never called under crawler lock.
- Makefile: `all`; `check-deps` (order-only prereq, no forced LTO relink); `check` builds `tests/.check/store_{stress,threads}` with `CHECK_CFLAGS` (default `-O1 -g -Wall -Wextra -Wno-unused-parameter`): seeds 1-3 (2000 ops, 2 rounds), gzip run, threads (4, 2000 ops), GUI; `clean` removes binary + `tests/.check`; `install`.
- `store_stress` covers put/update/evict/reload/clear, remove-matching, visits, TTL order, legacy 6-column, code-1, CRLF, compression/dedupe, tombstones, demotion, compaction. `store_threads`: concurrent put/read/has/set_limit/clear on private + shared URLs, barrier checks count/bytes/content/MIME.
- `gui_smoke.sh`: needs `xvfb-run`, `dbus-run-session` (GApplication never activates without D-Bus), `xwininfo`, `pgrep`/`pkill`, `ps`, `setsid`, `timeout`; private HOME; 10 s; expects 124 (survived); asserts "STI eLMS" window; prints stderr; kills only own-session leftovers; cleans up.
- `build-deb.sh <version> <binary>` -> `sti-elms_<version>_<arch>.deb` (desktop, icon, dictionary; Depends = minimums). Flatpak: `org.gnome.Platform` 46, `make -C linux`, installs under `/app`; finish args network, IPC, Wayland/X11, PulseAudio, DRI, `xdg-download`, notifications.
- CI: `linux` matrix (ubuntu-latest, ubuntu-24.04-arm): deps, release-script tests, `make -C linux` + `check`, `build-deb.sh`; `flatpak` matrix x86_64/aarch64. Version = release tag minus `v` (`APP_VERSION`; Flatpak manifest rewritten by `sed`).

## 10. Maintenance tasks

1. In-app hosts: `INTERNAL_SUFFIXES` (main.c); crawl scope separate: `host_allowed` (site_crawler.c).
2. Cache type: `CACHE_ITEMS` (main.c); `CrawlConfig`, `crawl_config_from_settings`, `should_cache_category`, `site_crawler_default_for`; keep class only if new category.
3. Priority/retention: category enum, `category_of_locked`, `keep_class_of`.
4. Tuning: `CRAWL_*` defines.
5. Store format: new encoding code, keep 0/1/2 readers, update `ensure_loaded_locked` validation, append/compact formats, tests; old indexes must load.
6. Eviction: `candidate_compare`, `evict_if_needed_locked` (`store_stress` covers).
7. Dictionary: replace `assets/elms-dict.zstd` (Makefile `realpath`; `STI_ELMS_DICT` overrides).
8. Menu: `build_menu` + `sync_menu_checks` + callback; keep `syncing_menu`.
9. Theme: `PAGE_THEME_SCRIPT` + `apply_chrome_theme`.
10. Debug: `debug_log_d/w/e` (no-op before formatting when disabled).
11. Sanitizers: see PLATFORM_GUIDE.md.
12. Release: CI sets `APP_VERSION` and the `build-deb.sh` version arg; Flatpak runtime if needed.

## 11. Gotchas and known limitations

- Offline fallback page lacks subresources; its links hit the network.
- Flatpak manifest warns pinned GNOME SDK may drop `webkit2gtk-4.1` (then older runtime or GTK4/WebKitGTK 6 port).
- libsoup < 3.4 leaks Cookie to redirect targets; runtime only logs missing `restarted`; `check-deps`/.deb enforce.
- Session detection heuristic, snapshot up to 30 s stale. `auto_crawl_started` set before login gate: rejected auto-crawl not retried until logout (apparently intentional once-per-login).
- Expiry is URL-based: redirect off `sti.edu` to non-login host isn't stored but doesn't stop crawl.
- One window per process. Open-failure dialog uses nested loop, guarded by `open_failure_active` + `app.window == parent`.
