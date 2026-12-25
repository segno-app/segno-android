#!/usr/bin/env bash
# One DHU for an Android Auto run on the primary, always muted: the silent ini by default.
# Run inside the primary lock (scripts/with-lock.sh device:primary ...), which exports SEGNO_DEVICE_SERIAL.
#   scripts/dhu-session.sh start     starts one DHU (refuses when one runs) and waits until it is connected (<= 3 min)
#   scripts/dhu-session.sh stop      stops the DHU this script started
#   scripts/dhu-session.sh shot F    DHU screenshot to F;   scripts/dhu-session.sh cmd "tap x y"   any DHU console command
# DHU_CONFIG overrides the ini; never point it at a config with a media sink that plays out loud.
set -euo pipefail
DIR=${SEGNO_DHU_DIR:-$HOME/dhu-keepalive/session}
CONFIG=${DHU_CONFIG:-$HOME/dhu-keepalive/dhu-720p-silent.ini}
START="$HOME/Start Android Auto DHU.command"
mkdir -p "$DIR"
case "${1:-}" in
  start)
    [ -n "${SEGNO_DEVICE_SERIAL:-}" ] || { echo "dhu-session: run under scripts/with-lock.sh device:primary" >&2; exit 2; }
    if pgrep -x desktop-head-unit >/dev/null; then echo "dhu-session: a DHU is already running (one instance only)" >&2; exit 1; fi
    rm -f "$DIR/stdin"; mkfifo "$DIR/stdin"
    nohup /bin/sleep 100000 > "$DIR/stdin" 2>/dev/null & echo $! > "$DIR/holder.pid"
    nohup "$START" "$SEGNO_DEVICE_SERIAL" "$CONFIG" < "$DIR/stdin" > "$DIR/dhu.log" 2>&1 & echo $! > "$DIR/starter.pid"
    for _ in $(seq 1 60); do
      P=$(pgrep -x desktop-head-unit || true)
      if [ -n "$P" ] && lsof -nP -a -p "$P" -iTCP:5277 -sTCP:ESTABLISHED >/dev/null 2>&1; then echo "dhu-session: connected ($(basename "$CONFIG"))"; exit 0; fi
      sleep 3
    done
    echo "dhu-session: the DHU did not connect" >&2; exit 1 ;;
  stop)
    P=$(pgrep -x desktop-head-unit || true); [ -z "$P" ] || kill $P || true
    sleep 3; P=$(pgrep -x desktop-head-unit || true); [ -z "$P" ] || kill -9 $P || true
    for f in starter holder; do [ -f "$DIR/$f.pid" ] && kill "$(cat "$DIR/$f.pid")" 2>/dev/null || true; rm -f "$DIR/$f.pid"; done
    rm -f "$DIR/stdin"; echo "dhu-session: stopped" ;;
  shot) echo "screenshot $2" > "$DIR/stdin" ;;
  cmd) echo "$2" > "$DIR/stdin" ;;
  *) sed -n 2,8p "$0"; exit 2 ;;
esac
