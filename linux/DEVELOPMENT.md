# Linux

## Stack and source map

C application using GTK3, WebKitGTK 4.1, libsoup 3 and libzstd. The binary is linux/sti-elms; Flatpak uses the same source.

| Source | Responsibility |
| --- | --- |
| src/main.c | GTK window, WebView, navigation, menus, downloads and crawl orchestration |
| src/site_crawler.c | Priority queue, libsoup requests, redirect cookie policy and worker threads |
| src/offline_store.c | TSV index, payload storage, compression, deduplication and eviction |
| src/settings.c / src/debug_log.c | Persistent settings and diagnostic log |
| Makefile | Build, dependency checks, test suite and installation |

## Build and test

Debian / Ubuntu:

    sudo apt install build-essential pkg-config libgtk-3-dev libwebkit2gtk-4.1-dev libsoup-3.0-dev libzstd-dev xvfb x11-utils dbus
    make -C linux
    make -C linux check

Minimums: GLib 2.74, WebKitGTK 4.1 2.40, libsoup 3.4, GTK 3.24 and libzstd. Fedora and Arch package names are in their respective package managers.

Install to PREFIX (default /usr/local):

    sudo make -C linux install

CI builds x86-64 and ARM64 DEBs plus x86-64 and ARM64 Flatpaks.

## Runtime constraints

- The WebView profile persists under XDG data/cache paths. Settings and the app-managed store are under $XDG_DATA_HOME or ~/.local/share/STIeLMSCache.
- WebKitGTK has no app-level HTTPS request interception here. Offline fallback applies only to a failed main-frame navigation with a cached HTML/XML document; relative subresources are not rewritten.
- Crawl scope is HTTPS STI hosts. libsoup 3.4 is required so redirect callbacks can re-scope Cookie headers; older versions risk forwarding session cookies.
- Text compression uses the repository zstd dictionary at level 19 when available. Missing dictionary support falls back to legacy compression.
- Release checks run at launch and every 12 hours while the app is running. Installation remains manual.
- The app-managed cache and WebKit profile are not application-encrypted.

For shared storage format and limitations, see [../ARCHITECTURE.md](../ARCHITECTURE.md).
