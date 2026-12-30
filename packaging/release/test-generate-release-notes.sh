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
  GENERATED_CHANGES=$'- fix: verify generated release notes\n- feat: add a download example' \
  bash "$repo_root/packaging/release/generate-release-notes.sh"
)"

assert_contains() {
  if ! grep -Fq -- "$1" <<< "$notes"; then
    echo "Missing expected release-note content: $1" >&2
    exit 1
  fi
}

assert_contains "# STI eLMS $tag"
assert_contains "**Version:** 0.9.999"
assert_contains "**Build commit:** ${bt}deadbeef1234${bt}"
assert_contains "- fix: verify generated release notes"
assert_contains "[Setup EXE](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-windows-x64-setup.exe)"
assert_contains "[Debug APK](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-android-universal-debug.apk)"
assert_contains "[Unsigned IPA](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-ios-unsigned.ipa)"
assert_contains "[SHA256SUMS](https://github.com/$repo/releases/download/$tag/STIeLMS-$tag-SHA256SUMS)"
assert_contains "${bt}sha256sum -c SHA256SUMS${bt}"
assert_contains "${bt}flatpak install ./STIeLMS-$tag-<arch>.flatpak${bt}"
assert_contains "Built from ${bt}deadbeef1234${bt} on ${bt}test-release-branch${bt}"

echo "Release notes and download matrix tests passed."
