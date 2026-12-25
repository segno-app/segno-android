#!/usr/bin/env bash
# The ONE Android Auto DHU for this project. It runs on the dev VM in a visible window and talks to emulator-5556 on the host.
# Usage: scripts/dhu-vm.sh start | stop | status
# The supervisor restarts the DHU when it exits (for example "Failed to read from transport"), with backoff, and logs each exit.
# Tests only send commands to it (echo "screenshot /tmp/x.png" > /tmp/dhu_in) and never start, stop or restart it, or Android Auto.
set -u
source ~/.zprofile 2>/dev/null || true
SDK=/opt/homebrew/share/android-commandlinetools
ADB="$SDK/platform-tools/adb"; DHU_DIR="$SDK/extras/google/auto"
# Host that runs the emulator's adb server: SEGNO_ADB_HOST, else segno.adb.host in ~/.segno-dev.properties,
# else the host part of ADB_SERVER_SOCKET (tcp:<host>:<port>, set in ~/.zprofile). Checked only when starting.
HOST=${SEGNO_ADB_HOST:-}
if [[ -z $HOST ]]; then
  HOST=$(python3 -I "$(cd "$(dirname "$0")/.." && pwd)/tools/common/javaprops.py" segno.adb.host 2>/dev/null || true)
fi
if [[ -z $HOST && ${ADB_SERVER_SOCKET:-} == tcp:* ]]; then
  HOST=${ADB_SERVER_SOCKET#tcp:}; HOST=${HOST%:*}
fi
DHU_IN=/tmp/dhu_in; DHU_LOG=/tmp/dhu.log; SUP_LOG=/tmp/dhu-supervisor.log; PIDF=/tmp/dhu-supervisor.pid
export ANDROID_SERIAL=emulator-5556

supervise() {
  local backoff=5
  while true; do
    "$ADB" forward tcp:5277 tcp:5277 >/dev/null 2>&1
    [[ -p $DHU_IN ]] || { rm -f "$DHU_IN"; mkfifo "$DHU_IN"; }
    # A dedicated writer keeps the pipe open; if stdin hits EOF the DHU exits at once.
    [[ -f /tmp/dhu-writer.pid ]] && kill -0 "$(cat /tmp/dhu-writer.pid)" 2>/dev/null || { (sleep 999999 > "$DHU_IN" & echo $! > /tmp/dhu-writer.pid); }
    local start=$(date +%s)
    echo "$(date -u +%FT%TZ) start (backoff ${backoff}s)" >> "$SUP_LOG"
    (cd "$DHU_DIR" && ./desktop-head-unit --adb=$HOST:5277 --config=config/default_1080p.ini < "$DHU_IN" >> "$DHU_LOG" 2>&1)
    local rc=$? ran=$(( $(date +%s) - start ))
    echo "$(date -u +%FT%TZ) exit rc=$rc after ${ran}s: $(grep -E 'disconnect|Exiting|error' -i "$DHU_LOG" | tail -1)" >> "$SUP_LOG"
    [[ -f /tmp/dhu-supervisor.stop ]] && break
    if (( ran > 300 )); then backoff=5; else backoff=$(( backoff < 60 ? backoff * 2 : 60 )); fi
    sleep "$backoff"
  done
}

case "${1:-status}" in
  start)
    [[ -n $HOST ]] || { echo "dhu-vm.sh: no adb host: set SEGNO_ADB_HOST, segno.adb.host in ~/.segno-dev.properties, or ADB_SERVER_SOCKET" >&2; exit 1; }
    if [[ -f $PIDF ]] && kill -0 "$(cat $PIDF)" 2>/dev/null; then echo "DHU supervisor already running (pid $(cat $PIDF))"; exit 0; fi
    rm -f /tmp/dhu-supervisor.stop
    nohup bash "$0" _run > /dev/null 2>&1 & echo $! > "$PIDF"; disown
    echo "DHU supervisor started (pid $(cat $PIDF)). Log: $SUP_LOG, DHU output: $DHU_LOG" ;;
  _run) supervise ;;
  stop)
    touch /tmp/dhu-supervisor.stop; echo quit > "$DHU_IN" 2>/dev/null &
    sleep 2; pkill -f "desktop-head-unit --adb" ; [[ -f $PIDF ]] && kill "$(cat $PIDF)" 2>/dev/null; rm -f "$PIDF"; echo stopped ;;
  status)
    if [[ -f $PIDF ]] && kill -0 "$(cat $PIDF)" 2>/dev/null; then echo "supervisor running (pid $(cat $PIDF))"; else echo "supervisor not running"; fi
    pgrep -fl "desktop-head-unit --adb" | head -1; tail -3 "$SUP_LOG" 2>/dev/null ;;
esac
