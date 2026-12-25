#!/usr/bin/env bash
# Usage: scripts/restart-primary.sh [--dry-run]
# Restarts the owner's Android Auto emulator (role primary, AVD segno.emu.primary.avd in ~/.segno-dev.properties, else Segno_Auto_Phone; emulator-5556 on the local adb server)
# exactly like the owner's launcher. Whether agents may run it is decided outside this script (docs/rules/devices.md).
#   * local adb server only: refuses if ADB_SERVER_SOCKET / ANDROID_ADB_SERVER_ADDRESS / ANDROID_ADB_SERVER_PORT point
#     elsewhere, and primary must resolve to emulator-5556 on the default server;
#   * the AVD must be in ~/.android/avd (ANDROID_AVD_HOME is set to that explicitly);
#   * takes the primary lock without waiting (SEGNO_LOCK_NOWAIT; exit 75 while a test holds it, stale locks are recovered);
#   * `adb -s emulator-5556 emu kill` only: never adb kill-server, never kill -9, never a wipe, no app or settings changes;
#   * every adb call is bounded, and the whole restart has one deadline (<= 7 min, then exit 5).
# The DHU is not touched; the owner's keep-alive watcher reconnects it. Log: ${TMPDIR:-/tmp}/segno-restart-primary.log.
set -u
here=$(cd "$(dirname "$0")" && pwd)
source "$here/lib/env.sh"
dry=0
case $# in 0) ;; 1) [[ $1 == --dry-run ]] && dry=1 || { echo "usage: restart-primary.sh [--dry-run]" >&2; exit 2; } ;;
  *) echo "usage: restart-primary.sh [--dry-run]" >&2; exit 2 ;; esac
for v in ADB_SERVER_SOCKET ANDROID_ADB_SERVER_ADDRESS ANDROID_ADB_SERVER_PORT; do
  [[ -z ${!v:-} ]] || { echo "restart-primary: $v is set; this script only talks to the local default adb server" >&2; exit 2; }
done
serial=emulator-5556 port=5556
avd=$(python3 -I "$here/../tools/common/javaprops.py" segno.emu.primary.avd || echo Segno_Auto_Phone)
[[ $avd =~ ^[A-Za-z0-9_]+$ ]] || { echo "restart-primary: segno.emu.primary.avd is not an AVD name" >&2; exit 2; }
avd_home=$HOME/.android/avd
[[ -f $avd_home/$avd.ini && -d $avd_home/$avd.avd ]] || { echo "restart-primary: $avd not found in $avd_home" >&2; exit 2; }
desc=$(python3 -I "$here/../tools/common/devices.py" describe primary) || exit 2
[[ $desc == "primary: serial $serial, adb server default" ]] || { echo "restart-primary: primary is not $serial on the default adb server ($desc)" >&2; exit 2; }
emulator_bin=${ANDROID_HOME:?}/emulator/emulator
emu_args="-avd $avd -port $port -cores 2 -memory 2048 -gpu host -feature -Vulkan -no-boot-anim -no-audio -no-snapshot -partition-size 16384"
log=${TMPDIR:-/tmp}/segno-restart-primary.log
if (( dry )); then
  echo "dry-run: primary = $serial (local default adb server), AVD $avd_home/$avd, qemu pid $(pgrep -f "qemu.*-avd $avd( |$)" | tr '\n' ' ')"
  echo "dry-run: lock status: $(python3 -I "$here/../tools/common/devices.py" status | sed -n 's/^primary: .*; lock //p')"
  echo "dry-run: would take the primary lock without waiting (exit 75 if a test holds it)"
  echo "dry-run: would run: adb -s $serial emu kill (bounded), wait <= 60 s for qemu to exit (no kill -9; exit 4 otherwise)"
  echo "dry-run: would run: ANDROID_AVD_HOME=$avd_home nohup $emulator_bin $emu_args > $log"
  echo "dry-run: would wait for sys.boot_completed=1 (whole restart <= 7 min)"
  exit 0
fi
export serial avd avd_home log emulator_bin emu_args here
SEGNO_LOCK_NOWAIT=1 exec "$here/with-lock.sh" device bash -c '
  deadline=$((SECONDS + 420))
  left() { local r=$((deadline - SECONDS)); (( r < $1 )) && echo $(( r > 1 ? r : 1 )) || echo "$1"; }
  t() { local s; s=$(left "$1"); shift; perl -e "alarm shift; exec @ARGV" "$s" "$@"; }   # bounded by the deadline too
  # revalidate under the lock: the configuration may have changed since the checks above
  [[ $SEGNO_DEVICE_SERIAL == "$serial" && -z ${ADB_SERVER_SOCKET:-} && -z ${ANDROID_ADB_SERVER_ADDRESS:-} && -z ${ANDROID_ADB_SERVER_PORT:-} ]] \
    || { echo "restart-primary: primary changed (not $serial on the local default server); nothing done" >&2; exit 2; }
  [[ $(python3 -I "$here/../tools/common/devices.py" describe primary) == "primary: serial $serial, adb server default" ]] \
    || { echo "restart-primary: primary changed; nothing done" >&2; exit 2; }
  qemu() { pgrep -f "qemu.*-avd $avd( |\$)" >/dev/null; }
  t 20 adb -s "$serial" emu kill
  for _ in $(seq 1 60); do qemu || break; sleep 1; done
  qemu && { echo "restart-primary: $avd still running after emu kill; not force-killing" >&2; exit 4; }
  ANDROID_AVD_HOME=$avd_home nohup "$emulator_bin" $emu_args > "$log" 2>&1 < /dev/null &
  while (( SECONDS < deadline )); do
    [[ $(t 10 adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d "\r") == 1 ]] && { echo "restart-primary: $serial booted"; exit 0; }
    (( SECONDS + 2 < deadline )) && sleep 2 || break
  done
  echo "restart-primary: $serial did not boot in time (log: $log)" >&2; exit 5'
