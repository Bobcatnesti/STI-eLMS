#!/usr/bin/env bash
set -euo pipefail

: "${RELEASE_TAG:?RELEASE_TAG is required}"
: "${RELEASE_VERSION:?RELEASE_VERSION is required}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"
: "${GITHUB_SHA:?GITHUB_SHA is required}"
: "${GITHUB_REF_NAME:?GITHUB_REF_NAME is required}"
: "${GENERATED_CHANGES:=No change summary was generated.}"

asset() {
  if [[ "$#" -ne 2 ]]; then
    echo "asset() expects exactly LABEL and FILENAME" >&2
    return 2
  fi
  printf '[%s](https://github.com/%s/releases/download/%s/STIeLMS-%s-%s)' \
    "$1" "$GITHUB_REPOSITORY" "$RELEASE_TAG" "$RELEASE_TAG" "$2"
}

APK="$(asset Universal android-universal.apk)"
ANDROID_DEBUG_APK="$(asset "Debug APK" android-universal-debug.apk)"
WIN_X64="$(asset "Setup EXE" windows-x64-setup.exe) $(asset MSI windows-x64.msi) $(asset ZIP windows-x64.zip)"
WIN_ARM64="$(asset "Setup EXE" windows-arm64-setup.exe) $(asset MSI windows-arm64.msi) $(asset ZIP windows-arm64.zip)"
WIN_X86="$(asset "Setup EXE" windows-x86-setup.exe) $(asset MSI windows-x86.msi) $(asset ZIP windows-x86.zip)"
LIN_X64="$(asset '.deb' linux-amd64.deb) $(asset "Raw binary" linux-x86_64)"
LIN_ARM64="$(asset '.deb' linux-arm64.deb) $(asset "Raw binary" linux-arm64)"
FLAT_X64="$(asset Flatpak x86_64.flatpak)"
FLAT_ARM64="$(asset Flatpak aarch64.flatpak)"
IOS_SIM="$(asset "Universal simulator ZIP" ios-simulator.zip)"
IOS_IPA="$(asset "Unsigned iOS IPA" ios-unsigned.ipa)"
MAC_DMG="$(asset "Universal macOS DMG" macos.dmg)"
WIN_ALL="**x64:** ${WIN_X64}; **x86:** ${WIN_X86}; **ARM64:** ${WIN_ARM64}"
LIN_ALL="**x86_64:** ${LIN_X64}; **ARM64:** ${LIN_ARM64}"
FLAT_ALL="**x86_64:** ${FLAT_X64}; **AArch64:** ${FLAT_ARM64}"
ANDROID_ALL="${APK} ${ANDROID_DEBUG_APK}"
APPLE_ALL="**iOS:** ${IOS_IPA} ${IOS_SIM}; **macOS:** ${MAC_DMG}"
CHECKSUMS="[SHA256SUMS](https://github.com/${GITHUB_REPOSITORY}/releases/download/${RELEASE_TAG}/SHA256SUMS)"
BT=$'\x60'

# GitHub's generated notes already include a "What's Changed" heading. The
# release template owns that heading and places the section after downloads.
# Strip only that heading; retain PR bullets, contributor credits, and changelog.
changes="$(printf '%s\n' "$GENERATED_CHANGES" |
  sed -E '/^[[:space:]]*#{1,6}[[:space:]]*What.s[[:space:]]+Changed[[:space:]]*$/Id')"
changes="$(printf '%s\n' "$changes" | sed '/^[[:space:]]*$/N;/^\n$/D')"

cat <<EOF
# STI eLMS ${RELEASE_TAG}

**Version:** ${RELEASE_VERSION}
**Build commit:** ${BT}${GITHUB_SHA}${BT}

## Downloads

Choose the installer for your operating system and architecture. The Android APK is a universal build.

| Platform | Architectures / targets | Release downloads |
| --- | --- | --- |
| Windows | x64, x86, ARM64 | ${WIN_ALL} |
| Linux (Ubuntu build; Debian/Ubuntu .deb) | x86_64, ARM64 | ${LIN_ALL} |
| Flatpak | x86_64, AArch64 | ${FLAT_ALL} |
| Android | armeabi-v7a, arm64-v8a, x86, x86_64 | ${ANDROID_ALL} |
| Apple (iOS / macOS) | iOS device: ARM64; iOS Simulator: ARM64 + x86_64; macOS: ARM64 + x86_64 | ${APPLE_ALL} |

## Verifying downloads

Download the checksum file and run ${BT}sha256sum -c SHA256SUMS${BT} from the same directory as the release assets.

${CHECKSUMS}

## Platform notes

- **Android:** Android 5.0+. Universal APK includes ${BT}armeabi-v7a${BT}, ${BT}arm64-v8a${BT}, ${BT}x86${BT}, and ${BT}x86_64${BT}. RISC-V is not supported by the bundled zstd-jni native library. Allow installation from this source.
- **Windows:** Windows 10/11. Separate x64, x86, and ARM64 setup EXE, MSI, and ZIP builds. The MSI installs to Program Files with a Start-menu shortcut. WebView2 is required.
- **Linux:** The .deb packages target Debian/Ubuntu-family distributions that meet the declared runtime dependencies. Raw binaries are built on Ubuntu and require GTK3, WebKitGTK 4.1, libsoup 3, and zstd. For other supported distributions, use Flatpak where available.
- **Flatpak:** x86-64 and ARM64 bundles. Install with ${BT}flatpak install ./STIeLMS-${RELEASE_TAG}-<arch>.flatpak${BT}.
- **iOS:** Unsigned ARM64 IPA for sideloading with AltStore/Sideloadly. Universal simulator ZIP requires Xcode.
- **macOS:** Unsigned universal DMG for Apple Silicon and Intel. On first launch, Control-click the app and choose Open.

## What's Changed

${changes}

---

Built from ${BT}${GITHUB_SHA}${BT} on ${BT}${GITHUB_REF_NAME}${BT}.
EOF
