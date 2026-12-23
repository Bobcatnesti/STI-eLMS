# Linux app

Native GTK3 + WebKitGTK 4.1 wrapper for <https://elms.sti.edu/> written in C,
with a persistent profile, an offline page crawler and the same cache controls
as the Android/Windows apps. Builds only on Linux: the Makefile needs GTK and
WebKitGTK development packages.

## Dependencies

- Debian/Ubuntu: `sudo apt install build-essential pkg-config libgtk-3-dev libwebkit2gtk-4.1-dev libsoup-3.0-dev libzstd-dev`
- Fedora: `sudo dnf install gcc make pkgconf gtk3-devel webkit2gtk4.1-devel libsoup3-devel libzstd-devel`
- Arch: `sudo pacman -S base-devel pkgconf gtk3 webkit2gtk-4.1 libsoup3 zstd`

Minimum versions (all declared in the .deb):

- GLib >= 2.74 (`G_APPLICATION_DEFAULT_FLAGS`) - checked by `make check-deps`
- WebKitGTK 4.1 >= 2.40 (`webkit_web_view_evaluate_javascript`) - checked by
  `make check-deps`
- libsoup 3 >= 3.4 (`SoupMessage::restarted` re-scopes the Cookie header
  after redirects; older versions would silently leak the session cookie to
  a redirect target) - checked by `make check-deps`
- GTK 3 >= 3.24 - enforced by the .deb dependency only; `make check-deps`
  does not check it (it covers webkit2gtk-4.1, glib-2.0, libsoup-3.0 and
  libzstd)

For the test scripts: `sudo apt install xvfb x11-utils dbus procps util-linux coreutils` (plus a
compiler and `pkg-config`).

## Build, run, install

```bash
cd linux
make            # -O3 -flto, -Wall -Wextra
./sti-elms
sudo make install   # binary, .desktop entry, icon and zstd dictionary (PREFIX=/usr/local)
```

`make clean` removes the binary.

## Features

- WebView around elms.sti.edu. STI/NeoLMS hosts and the Microsoft Entra ID
  login domains stay inside the app; everything else opens in the default
  browser. If no browser is available, a dialog shows the URL with Copy link
  and, for web links, Open inside the app. `target="_blank"` /
  `window.open()` navigations are folded into the same view so the session
  stays in one cookie jar.
- Persistent profile: cookies, local storage and the HTTP cache survive
  restarts.
- Toolbar: Back, Refresh, Menu.
- Menu:
  - **Refresh**
  - **Cache site** / **Stop caching**
  - **Cache-first**: switches WebKit's cache model between network-first
    (`WEB_BROWSER`) and cache-first (`DOCUMENT_VIEWER`).
  - **Data saver**: blocks images.
  - **Auto-crawl**: starts caching automatically on the dashboard after login
    (off by default). Turning it on starts a crawl right away when none is running.
  - **Wi-Fi Cache only**: the crawler pauses while only mobile data is
    available (wired ethernet counts as allowed).
  - **What to cache**: per-type switches - enrolled/finished courses,
    messages, notifications, to-do, calendar, files, other pages, images,
    styles, scripts, documents, PDF, video, audio, large files (over 10 MB).
    Finished course and Video are off by default. Each label shows what that
    type already uses, e.g. **Video (312.4 MB)**. Unchecking a type that has
    cached data asks "Delete the cached ... now?" (Delete/Keep); Delete prunes
    the entries on a worker thread and reports the freed size in the status
    line.
  - **Cache limit...**: 100-8000 MB (default 500 MB).
  - **Clear cache**
  - **Debug logging** and **Debug log...** (300-line in-app log, view/save;
    turning logging off clears it)
- The crawler starts automatically on the dashboard after login when
  **Auto-crawl** is enabled in the menu (or `auto_crawl=true` in
  `settings.conf`). It
  uses a priority queue
  ordered by content category, dedupes via canonical URL hashes, waits 750 ms
  between requests, backs off 30 s on HTTP 429/503 (each URL is retried at
  most 3 times), skips logout/delete URLs,
  and caps at 20000 pages / 100000 seen URLs. Session expiry is detected with
  a URL heuristic: a fetch whose final URL is a Microsoft login page or
  contains `/log_in` stops the crawl. Responses that end up on a host outside
  `*.sti.edu` are never stored. One or two worker threads depending on CPU
  count.
- Session cookies are only attached to https requests for `*.sti.edu` hosts,
  also after a cross-host redirect; plain http links are never crawled.
- Downloads go to the user's Downloads folder with a unique name (existing
  files are never overwritten); the status line reports finished/failed
  downloads.
- Status line at the bottom for crawl progress and cache messages.
- The app chrome follows the eLMS page theme: the page background is sampled
  after every main-frame load and again as soon as the page's own JavaScript
  flips it (a MutationObserver injected at document start reports luminance
  changes over a WebKit message channel), and the toolbar/status line switch
  between light and dark colors (GTK's dark theme preference is toggled too).
  Dark pages also get dark scrollbars.

## Offline serving (limitation)

WebKitGTK 4.1 has no request interception API, so the app cannot serve
arbitrary HTTP requests from the offline store. Only a failed main-frame
navigation to an already-cached HTML/XML page falls back: the cached copy is
written to `<data dir>/offline-render/offline-page.html` and loaded through
`file://`. Subresources (CSS, images, JS) are not rewritten to cached copies,
so the fallback page can render without its assets. When nothing is cached,
the "You're offline" info bar is shown with a Retry button.

## Where data is stored

- `~/.local/share/STIeLMSCache/`
  - `settings.conf` - menu preferences
  - `offline-cache/index.tsv` + content-addressed payload files (SHA1 of the
    stored bytes; text pages are compressed with zstd + the eLMS dictionary,
    identical content is stored once)
  - `offline-render/offline-page.html` - last offline fallback page
  - WebKit website data (cookies, local storage, ...)
- `~/.cache/STIeLMSCache/` - WebKit HTTP cache

`$XDG_DATA_HOME` and `$XDG_CACHE_HOME` are honored.

Textual payloads are compressed with zstd level 19 and the trained eLMS
dictionary (`elms-dict.zstd`). `make install` puts it in
`$(PREFIX)/share/sti-elms/`; the app also looks in `/usr/share/sti-elms/`,
`/usr/local/share/sti-elms/` and `/app/share/sti-elms/` (Flatpak), and
`STI_ELMS_DICT=/path/to/elms-dict.zstd` overrides all of them. An explicitly
empty `STI_ELMS_DICT=` disables the dictionary instead. Without the
dictionary the store falls back to gzip, and old code-1 entries stay readable
either way.

The offline store is capped (default 500 MB). When it overflows, entries are
evicted by importance: entries older than 30 days first (the TTL only
reorders eviction - nothing is deleted on a timer), then finished courses,
other pages, files, calendar, to-do, notifications, messages, enrolled
courses; oldest first within a class.

When the dashboard reports a different user id than the stored
`last_user_id`, all entries are demoted (keep class -1) instead of deleted:
the previous account's pages are evicted first as the new account caches,
and a status message says so.

## Tests

`make check` builds and runs everything below in one command: the stress
test over seeds 1-3 with the dictionary (`assets/elms-dict.zstd`, when
present), one gzip-fallback run (`STI_ELMS_DICT=` disables the dictionary),
the threaded test and the GUI smoke test. Seeds, ops, rounds and thread
count can be overridden (`CHECK_FIRST_SEED`, `CHECK_LAST_SEED`, `CHECK_OPS`,
`CHECK_ROUNDS`, `CHECK_THREADS`). The GUI part needs the test tools listed
above.

`tests/store_stress.c` is a model-checked stress test of the offline store
(put/update/evict/reload/clear plus remove-matching, entry visits and TTL
eviction ordering). It is not part of the default `make` build:

```bash
cd linux
cc -O1 -g -I src tests/store_stress.c src/offline_store.c \
    $(pkg-config --cflags --libs glib-2.0) -lz -lzstd -o store_stress
STI_ELMS_DICT=../assets/elms-dict.zstd ./store_stress <seed> <ops> <rounds>
```

Add `-fsanitize=address,undefined` for an ASan/UBSan build.

`tests/run_stress.sh <binary> <first-seed> <last-seed> <ops> <rounds> <log>`
runs the stress test over a seed range and exits non-zero if any seed failed
(invoke it as `bash tests/run_stress.sh` if the executable bit was lost, e.g.
on a Windows checkout).

`tests/store_threads.c` is the threaded variant: several threads put, read,
has, set_limit and clear concurrently on private URLs plus a few shared
ones while a barrier periodically checks count/bytes and every entry's
content against a per-thread model. Note that ThreadSanitizer cannot see
GLib's futex-based `GMutex` and reports false races even for correctly
locked code, so use ASan/UBSan (TSan is only useful with a TSan-instrumented
GLib):

```bash
cc -O1 -g -fsanitize=address,undefined -fno-omit-frame-pointer -I src \
    tests/store_threads.c src/offline_store.c \
    $(pkg-config --cflags --libs glib-2.0) -lz -lzstd -o store_threads_asan
./store_threads_asan <threads> <ops> <seed>
```

`tests/gui_smoke.sh` starts the app for 10 s on a private Xvfb display inside
a private D-Bus session, asserts the main window appeared and the app survived
the full 10 s, prints stderr, checks for leftover processes in the app's own
session (killing only those), and always cleans up its temporary files and
HOME (needs `xvfb-run`, `dbus-run-session`, `xwininfo`, `setsid`, `pgrep`/`pkill`,
`ps` and `timeout` from coreutils; build the app first). It exits non-zero on
failure.

## Audit notes

Recorded during the repository audits on the Ubuntu box (`wyse-muse`); they
describe the audited commit.

Verified dynamically:

- `make` builds with 0 warnings; `make check` passes (store stress over
  several seeds with the dictionary, one gzip-fallback run, the threaded test
  and the GUI smoke test under Xvfb with a private D-Bus session).
- The store stress test is clean under ASan/UBSan. TSan is not usable with
  stock GLib mutexes (false races).
- Binary sizes at audit time: 84,168 B final build, 75,976 B in the .deb test
  package.

Not verified: a real login, crawling and offline-fallback rendering in a real
desktop session.
