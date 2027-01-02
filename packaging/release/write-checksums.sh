#!/usr/bin/env bash
set -euo pipefail

# Emits SHA256SUMS over release assets (sorted, self-excluded).

output_dir="${1:-dist}"
if [[ ! -d "$output_dir" ]]; then
  echo "Checksum output directory does not exist: $output_dir" >&2
  exit 1
fi

# Use NUL-delimited names so checksum generation also works if an asset name
# contains spaces or shell metacharacters. Paths are relative to the release
# directory, so `sha256sum --check SHA256SUMS` works from that same directory.
(
  cd "$output_dir"
  find . -mindepth 1 -maxdepth 1 -type f ! -name SHA256SUMS -print0 |
    LC_ALL=C sort -z |
    xargs -0 -r sha256sum > SHA256SUMS
)
