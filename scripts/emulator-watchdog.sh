#!/usr/bin/env bash
# Usage: scripts/emulator-watchdog.sh --once [--dry-run] [--role tertiary|quaternary ...]
#        scripts/emulator-watchdog.sh --loop [SECONDS] [--dry-run]     (default 120 s; a zero-token background process)
#        scripts/emulator-watchdog.sh --kick <role>                    (with-lock.sh, detached: restart a down dev-host role)
# Restarts a missing dev-host test emulator (tertiary, quaternary) with its own start script on <dev-host> over SSH, waits
# (<= 4 min) for `device` + sys.boot_completed=1 and logs one line to $SEGNO_WORK_ROOT/reports/emulator-watchdog.log.
# Never restarts a booting emulator; at most one restart per role per 10 min; gives up after 3 failed restarts in an hour.
# The SSH alias comes from $SEGNO_DEVHOST_SSH or segno.devhost.ssh in ~/.segno-dev.properties (never printed). Details and
# exit codes: tools/common/emulator_watchdog.py.
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$here/lib/env.sh"
exec python3 -I "$here/../tools/common/emulator_watchdog.py" "$@"
