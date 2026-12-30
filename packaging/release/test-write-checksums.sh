#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

printf 'first test payload\n' > "$tmp/asset one.bin"
printf 'second test payload\n' > "$tmp/asset-two.bin"

bash "$repo_root/packaging/release/write-checksums.sh" "$tmp"
test -s "$tmp/SHA256SUMS"
(
  cd "$tmp"
  sha256sum --check SHA256SUMS
)
if grep -q 'SHA256SUMS' "$tmp/SHA256SUMS"; then
  echo "Checksum manifest must not include itself." >&2
  exit 1
fi
