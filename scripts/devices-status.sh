#!/usr/bin/env bash
# Usage: scripts/devices-status.sh
# One line per device role (primary, secondary, tertiary, quaternary; an unconfigured role says so): serial, adb server kind (never the address), adb state and
# who holds its with-lock.sh lock. Read-only: no adb server is started or changed beyond `adb get-state`.
here=$(cd "$(dirname "$0")" && pwd)
source "$here/lib/env.sh"
exec python3 -I "$here/../tools/common/devices.py" status
