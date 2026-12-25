#!/usr/bin/env bash
# Usage: scripts/safe-commit.sh <git commit arguments...>   e.g. scripts/safe-commit.sh -q -m "Message"
# Runs tools/common/secret_scan.py on the work tree and commits only when it is clean. The scan's own exit status
# decides; nothing is piped (`scan | tail` would hide a finding).
set -euo pipefail
root=$(git rev-parse --show-toplevel)
if ! python3 -I "$root/tools/common/secret_scan.py" --root "$root"; then
  echo "safe-commit: secret_scan found something; fix it first (nothing committed)" >&2
  exit 1
fi
exec git commit "$@"
