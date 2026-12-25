#!/usr/bin/env bash
# Usage: scripts/start-test-emulator.sh <avd-name> <even-port>     e.g. scripts/start-test-emulator.sh Segno_Mac_Secondary 5630
# Starts one of the agents' local test emulators (AVDs in $SEGNO_WORK_ROOT/avd) with the same parameters as the owner's own
# launcher for Segno_Auto_Phone: host GPU (headless -no-window falls back to software rendering and pins the CPU), 2 cores,
# 2 GB, no Vulkan, no snapshot, 16 GB data partition. Windowed on purpose. Local adb server only; never the primary's
# serial or the owner's AVDs in ~/.android/avd; never wipes, never touches the adb server. Every adb call is bounded and the
# boot wait has one deadline (4 min). Log: $SEGNO_WORK_ROOT/avd/<avd-name>.log.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
source "$here/lib/env.sh"
usage='usage: start-test-emulator.sh <avd-name> <even-port>'
avd=${1:?$usage}; port=${2:?$usage}
for v in ADB_SERVER_SOCKET ANDROID_ADB_SERVER_ADDRESS ANDROID_ADB_SERVER_PORT; do
  [[ -z ${!v:-} ]] || { echo "start-test-emulator: $v is set; local test emulators use the local default adb server" >&2; exit 2; }
done
[[ $port =~ ^5[5-6][0-9][02468]$ ]] || { echo "start-test-emulator: port must be even, 5500-5698" >&2; exit 2; }
desc=$(python3 -I "$here/../tools/common/devices.py" describe primary) || { echo "start-test-emulator: cannot resolve the primary role" >&2; exit 2; }
primary=$(sed -n 's/^primary: serial \([^,]*\),.*/\1/p' <<<"$desc")
[[ -n $primary ]] || { echo "start-test-emulator: cannot read the primary serial" >&2; exit 2; }
[[ emulator-$port != "$primary" && $port != 5556 ]] || { echo "start-test-emulator: emulator-$port is the primary's serial" >&2; exit 2; }
avd_home=${SEGNO_WORK_ROOT:?}/avd
ini=$avd_home/$avd.ini
[[ -f $ini ]] || { echo "start-test-emulator: no AVD $avd in $avd_home" >&2; exit 2; }
data=$(sed -n 's/^path=//p' "$ini")
real() { python3 -I -c 'import os, sys; print(os.path.realpath(sys.argv[1]))' "$1"; }
[[ -d $data && $(real "$data") == "$(real "$avd_home")/$avd.avd" ]] || { echo "start-test-emulator: $ini does not point to $avd_home/$avd.avd" >&2; exit 2; }
t() { local s=$1; shift; perl -e 'alarm shift; exec @ARGV' "$s" "$@"; }   # bounded command
running_avd() { t 10 adb -s "emulator-$port" emu avd name 2>/dev/null | tr -d '\r' | head -1; }
if t 10 adb -s "emulator-$port" get-state >/dev/null 2>&1; then
  name=$(running_avd)
  [[ $name == "$avd" ]] && { echo "start-test-emulator: emulator-$port ($avd) already runs"; exit 0; }
  echo "start-test-emulator: emulator-$port is taken by another emulator (${name:-unknown})" >&2; exit 2
fi
ANDROID_AVD_HOME=$avd_home nohup emulator -avd "$avd" -port "$port" -cores 2 -memory 2048 -gpu host -feature -Vulkan \
  -no-boot-anim -no-audio -no-snapshot -partition-size 16384 > "$avd_home/$avd.log" 2>&1 < /dev/null &
deadline=$((SECONDS + 240))
left() { local r=$((deadline - SECONDS)); (( r < $1 )) && echo $(( r > 1 ? r : 1 )) || echo "$1"; }
t() { local s; s=$(left "$1"); shift; perl -e 'alarm shift; exec @ARGV' "$s" "$@"; }   # now also bounded by the deadline
while (( SECONDS < deadline )); do
  if [[ $(t 10 adb -s "emulator-$port" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]]; then
    name=$(running_avd)
    [[ $name == "$avd" ]] || { echo "start-test-emulator: emulator-$port booted but runs ${name:-an unknown AVD}" >&2; exit 1; }
    echo "emulator-$port ($avd) booted"; exit 0
  fi
  (( SECONDS + 2 < deadline )) && sleep 2 || break
done
echo "start-test-emulator: emulator-$port did not boot within 4 min (log: $avd_home/$avd.log)" >&2; exit 1
