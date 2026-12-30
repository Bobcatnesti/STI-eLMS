#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tag="v0.9.999"
repo="Bobcatnesti/STI-eLMS"
bt=$'\x60'

notes="$(
  RELEASE_TAG="$tag" \
  RELEASE_VERSION="0.9.999" \
  GITHUB_REPOSITORY="$repo" \
  GITHUB_SHA="deadbeef1234" \
  GITHUB_REF_NAME="test-release-branch" \
  GENERATED_CHANGES=$'## What\'s Changed\n* fix: verify generated release notes by @tester in https://github.com/example/repo/pull/12\n\n## New Contributors\n* @tester made their first contribution\n\n**Full Changelog**: https://github.com/example/repo/compare/v0.9.998...v0.9.999' \
  bash "$repo_root/packaging/release/generate-release-notes.sh"
)"

assert_contains() {
  if ! grep -Fq -- "$1" <<< "$notes"; then
    echo "Missing expected release-note content: $1" >&2
    exit 1
  fi
}

assert_once() {
  local count
  count="$(grep -Fxc -- "$1" <<< "$notes" || true)"
  if [[ "$count" -ne 1 ]]; then
    echo "Expected exactly one occurrence of: $1 (found $count)" >&2
    exit 1
  fi
}

assert_not_contains() {
  if grep -Fq -- "$1" <<< "$notes"; then
    echo "Unexpected release-note content: $1" >&2
    exit 1
  fi
}

assert_contains "# STI eLMS $tag"
assert_contains "**Version:** 0.9.999"
assert_contains "**Build commit:** ${bt}deadbeef1234${bt}"
assert_contains "| Architecture | Windows | Debian / Ubuntu | Flatpak | Android | iOS | macOS |"
assert_contains "| x86-64 (64-bit) |"
assert_contains "| ARM64 |"
assert_contains "| ARMv7 (32-bit) | - | - | - |"
assert_contains "| x86 (32-bit) |"
assert_not_contains "| Platform | Architectures / targets | Release downloads |"
assert_contains "Raw binaries are built on Ubuntu"
assert_contains "The .deb packages target Debian/Ubuntu-family distributions"
assert_contains "[Setup EXE](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-windows-x64-setup.exe)"
assert_contains "[Debug APK](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-android-universal-debug.apk)"
assert_contains "[Unsigned iOS IPA](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-ios-unsigned.ipa)"
assert_contains "[Universal macOS DMG](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-macos.dmg)"
assert_contains "[Universal simulator ZIP](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-ios-simulator.zip)"
assert_contains "[.deb](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-linux-amd64.deb)"
assert_contains "[Raw binary](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-linux-x86_64)"
assert_contains "[SHA256SUMS](https://github.com/$repo/releases/download/$tag/SHA256SUMS)"
assert_contains "${bt}sha256sum -c SHA256SUMS${bt}"
assert_contains "${bt}flatpak install ./STIeLMS-$tag-<arch>.flatpak${bt}"
assert_contains "* fix: verify generated release notes"
assert_contains "## New Contributors"
assert_contains "* @tester made their first contribution"
assert_contains "**Full Changelog**:"
assert_contains "Built from ${bt}deadbeef1234${bt} on ${bt}test-release-branch${bt}"
assert_once "## What's Changed"

downloads_line="$(grep -n '^## Downloads$' <<< "$notes" | cut -d: -f1)"
changes_line="$(grep -n "^## What's Changed$" <<< "$notes" | cut -d: -f1)"
[[ "$downloads_line" -lt "$changes_line" ]] || {
  echo "Downloads matrix must appear before What's Changed." >&2
  exit 1
}

echo "Release notes layout, generated-heading normalization, and download matrix tests passed."
