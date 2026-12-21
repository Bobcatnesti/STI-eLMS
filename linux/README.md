# Linux app

Native GTK3 + WebKitGTK 4.1 wrapper in C. Build on Linux (cannot be compiled on
Windows without a cross toolchain and GTK sysroot).

## Dependencies

- Debian/Ubuntu: `sudo apt install build-essential libgtk-3-dev libwebkit2gtk-4.1-dev`
- Fedora: `sudo dnf install gcc gtk3-devel webkit2gtk4.1-devel`
- Arch: `sudo pacman -S base-devel gtk3 webkit2gtk-4.1`

## Build & run

```bash
cd linux
make
./sti-elms-cache
```

Install (binary + desktop entry):

```bash
sudo make install
```

## Behavior

- Persistent profile in `~/.local/share/STIeLMSCache` and `~/.cache/STIeLMSCache`:
  cookies, local storage and the HTTP cache survive restarts.
- Network-first by default (fresh dashboard); the **Cache-first** toolbar toggle
  switches WebKit to `DOCUMENT_VIEWER` cache model for offline reading.
- Entra ID login stays in the app; other sites open in the default browser.
- Downloads go to your Downloads folder.
- Offline info bar with Retry when a page is not cached.
