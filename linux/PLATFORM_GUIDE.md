[← Back to README](../README.md)

# Linux

C, GTK3 + WebKitGTK 4.1 wrapper for <https://elms.sti.edu/>; persistent profile, offline crawler, same cache controls as Android/Windows. Builds on Linux only. Internals: [DEVELOPMENT.md](DEVELOPMENT.md).

## Dependencies

- Debian/Ubuntu: `sudo apt install build-essential pkg-config libgtk-3-dev libwebkit2gtk-4.1-dev libsoup-3.0-dev libzstd-dev`
- Fedora: `sudo dnf install gcc make pkgconf gtk3-devel webkit2gtk4.1-devel libsoup3-devel libzstd-devel`
- Arch: `sudo pacman -S base-devel pkgconf gtk3 webkit2gtk-4.1 libsoup3 zstd`
- Tests: `sudo apt install xvfb x11-utils dbus procps util-linux coreutils` (+ compiler, `pkg-config`)

Minimums (declared in .deb; `make check-deps` checks all but GTK):

- GLib >= 2.74 (`G_APPLICATION_DEFAULT_FLAGS`)
- WebKitGTK 4.1 >= 2.40 (`webkit_web_view_evaluate_javascript`)
- libsoup >= 3.4 (`SoupMessage::restarted` re-scopes Cookie after redirects; older silently leaks session cookie)
- libzstd
- GTK >= 3.24 (.deb dependency only)

## Build, run, install

```bash
cd linux
make            # -O3 -flto, -Wall -Wextra
./sti-elms
sudo make install   # binary, .desktop entry, icon and zstd dictionary (PREFIX=/usr/local)
```

`make clean` removes the binary.

## Usage

- STI/NeoLMS hosts + Entra ID login domains stay in-app; else default browser (none: dialog with Copy link / Open inside the app for web). `_blank`/`window.open()` load in the same view. Cookies, local storage, HTTP cache persist.
- Toolbar: Back, Refresh, Menu. Status line: crawl/cache messages.
- Menu: **Refresh**; **Cache site** / **Stop caching**; **Cache-first** (WebKit cache model `WEB_BROWSER` <-> `DOCUMENT_VIEWER`); **Data saver** (block images); **Auto-crawl** (off by default; enabling starts a crawl if idle; or `auto_crawl=true`); **Wi-Fi Cache only** (pause on mobile data; ethernet allowed); **What to cache** (per type; Finished course, Video off; labels show usage; unchecking a cached type asks Delete/Keep; Delete runs in the background, status line reports freed size); **Cache limit...** (100-8000 MB, default 500); **Clear cache**; **Debug logging**, **Debug log...** (300 lines, view/save; disabling clears).
- Crawl: priority queue, 750 ms delay, 30 s back-off on 429/503 (max 3 retries), skips logout/delete, caps 20000 pages / 100000 URLs, 1-2 workers; final URL on Microsoft login or `/log_in` stops it; non-`*.sti.edu` responses never stored. Cookies only on https `*.sti.edu` (incl. after redirects); http never crawled.
- Desktop notification when a newer GitHub release exists (launch + every 12 h); click opens the release page; install manually.
- Downloads: Downloads folder, unique names, never overwrite; status line reports finished/failed.
- Theme follows page (light/dark, dark scrollbars).

## Offline serving (limitation)

No request interception in WebKitGTK 4.1: only a failed main-frame navigation to a cached HTML/XML page falls back, via `file://` copy `<data dir>/offline-render/offline-page.html`; CSS/images/JS not rewritten. Uncached: "You're offline" bar + Retry.

## Data

- `~/.local/share/STIeLMSCache/`: `settings.conf`, `offline-cache/` (`index.tsv` + content-addressed payloads, identical content stored once), `offline-render/`, WebKit website data.
- `~/.cache/STIeLMSCache/`: WebKit HTTP cache.
- `~/.config/STIeLMSCache/last-update-notified`: last announced release. `$XDG_DATA_HOME`, `$XDG_CACHE_HOME`, `$XDG_CONFIG_HOME` honored.
- Text compressed with zstd level 19 + `elms-dict.zstd`. `make install` puts it in `$(PREFIX)/share/sti-elms/`; also searched: `/usr/share/sti-elms/`, `/usr/local/share/sti-elms/`, `/app/share/sti-elms/` (Flatpak). `STI_ELMS_DICT=/path` overrides; `STI_ELMS_DICT=` (empty) disables -> gzip; code-1 entries stay readable either way.
- Eviction (default 500 MB): older than 30 days first (no timer), then finished courses, other, files, calendar, to-do, notifications, messages, enrolled; oldest first. New user id vs `last_user_id` demotes all to -1 (status message).

## Tests

`make check`: stress seeds 1-3 with `assets/elms-dict.zstd` (if present), one gzip-fallback run, threaded test, GUI smoke. Override: `CHECK_FIRST_SEED`, `CHECK_LAST_SEED`, `CHECK_OPS`, `CHECK_ROUNDS`, `CHECK_THREADS`.

Stress (model-checked store; not in default build; add `-fsanitize=address,undefined` for ASan/UBSan):

```bash
cd linux
cc -O1 -g -I src tests/store_stress.c src/offline_store.c \
    $(pkg-config --cflags --libs glib-2.0) -lz -lzstd -o store_stress
STI_ELMS_DICT=../assets/elms-dict.zstd ./store_stress <seed> <ops> <rounds>
```

`tests/run_stress.sh <binary> <first-seed> <last-seed> <ops> <rounds> <log>`: seed range, non-zero on any failure (`bash tests/run_stress.sh` if exec bit lost, e.g. Windows checkout).

Threaded (TSan false-positives on stock GLib futex `GMutex`; use ASan/UBSan):

```bash
cc -O1 -g -fsanitize=address,undefined -fno-omit-frame-pointer -I src \
    tests/store_threads.c src/offline_store.c \
    $(pkg-config --cflags --libs glib-2.0) -lz -lzstd -o store_threads_asan
./store_threads_asan <threads> <ops> <seed>
```

`tests/gui_smoke.sh`: build first; 10 s on private Xvfb + D-Bus; details in DEVELOPMENT.md section 9.

## Audit (Ubuntu `wyse-muse`, audited commit)

- `make` 0 warnings; `make check` passes; stress ASan/UBSan clean.
- Binary 84,168 B (final), 75,976 B (.deb test package).
- Unverified: real login, crawl, offline-fallback rendering on a desktop session.
