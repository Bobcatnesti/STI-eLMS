#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
bash "$repo_root/packaging/release/test-write-checksums.sh"
bash "$repo_root/packaging/release/test-generate-release-notes.sh"
