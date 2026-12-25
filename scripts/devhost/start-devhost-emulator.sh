#!/bin/bash
set -euo pipefail

# Usage: ~/start-devhost-emulator.sh <AVD>      (installed in the dev host's home; source: scripts/devhost/)
# Starts one headless test emulator on the dev host (x86_64, Play Store image, android-36). The AVD name ends in the role:
#   <name>_Tertiary    role tertiary,   emulator-5560, 4 cores, 3072 MB (Play Store; can host the DHU)
#   <name>_Quaternary  role quaternary, emulator-5562, 2 cores, 2560 MB
# The .ini files in ~/.android/avd may point (path=) to AVD folders on a shared disk. Docs: docs/emulators.md.
# Stop with ~/stop-devhost-emulator.sh <AVD>.
#
# Rendering: the emulator only reaches a host GPU through GLX, and it marks the
# GPU unusable when it cannot query one, so a bare headless run silently drops
# to SwiftShader. Xvfb supplies the display the query needs. Xvfb own GLX is
# software, so zink routes OpenGL over Vulkan instead, which does reach the
# Intel iGPU. Set SWIFTSHADER=1 to skip all of that and use software rendering.
AVD="${1:-}"
[[ "$AVD" =~ ^[A-Za-z0-9_]+$ ]] || { echo "usage: start-devhost-emulator.sh <name>_Tertiary|<name>_Quaternary"; exit 2; }
case "$AVD" in
  *_Tertiary)   PORT=5560 CORES=4 MEMORY=3072 ;;
  *_Quaternary) PORT=5562 CORES=2 MEMORY=2560 ;;
  *) echo "usage: start-devhost-emulator.sh <name>_Tertiary|<name>_Quaternary"; exit 2 ;;
esac
SDK="$HOME/android-sdk"
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
DEVICE=emulator-$PORT
XDISPLAY="${XDISPLAY:-:99}"
LOG_DIR="$(mktemp -d "/tmp/$AVD-launch.XXXXXX")"

export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export ANDROID_AVD_HOME="$HOME/.android/avd"

if [[ ! -x "$ADB" || ! -x "$EMULATOR" ]]; then
  echo "Android SDK tools were not found at $SDK."
  exit 1
fi

AVD_DIR=$(sed -n "s/^path=//p" "$ANDROID_AVD_HOME/$AVD.ini" 2>/dev/null || true)
if [[ -z "$AVD_DIR" || ! -f "$AVD_DIR/config.ini" ]]; then
  echo "AVD folder ${AVD_DIR:-(no path= in $ANDROID_AVD_HOME/$AVD.ini)} is missing. Is its disk mounted?"
  exit 1
fi

if [[ ! -w /dev/kvm ]]; then
  echo "No write access to /dev/kvm. Run: sudo usermod -aG kvm $USER  (then log in again)."
  exit 1
fi

start_xvfb() {
  [[ -S "/tmp/.X11-unix/X${XDISPLAY#:}" ]] && return 0
  command -v Xvfb > /dev/null || return 1
  nohup Xvfb "$XDISPLAY" -screen 0 1280x1024x24 \
    > "$LOG_DIR/xvfb.log" 2>&1 < /dev/null &
  for _ in {1..20}; do
    [[ -S "/tmp/.X11-unix/X${XDISPLAY#:}" ]] && return 0
    sleep 0.5
  done
  return 1
}

gpu_args=(-gpu swiftshader_indirect)
renderer="swiftshader (software)"
if [[ -z "${SWIFTSHADER:-}" ]]; then
  if start_xvfb; then
    export DISPLAY="$XDISPLAY"
    export GALLIUM_DRIVER=zink
    gpu_args=(-gpu host)
    renderer="host GPU on $XDISPLAY via zink"
  else
    echo "Xvfb did not start; falling back to software rendering."
    echo "Install it with: sudo apt install -y xvfb x11-xkb-utils"
  fi
fi

# ss renders a wildcard bind as "*:5037"; a localhost-only bind shows the
# address, so matching the wildcard is what tells us the LAN is covered.
adb_listening() {
  ss -lntH "sport = :5037" 2>/dev/null | grep -qE "[*]:5037|0\.0\.0\.0:5037|\[::\]:5037"
}

# The server must listen on the LAN as well as localhost. The emulator s own
# console/adb ports are localhost-only, so remote clients go through this server.
if ! adb_listening; then
  "$ADB" kill-server > /dev/null 2>&1 || true
  nohup "$ADB" -a -P 5037 nodaemon server \
    > "$LOG_DIR/adb.log" 2>&1 < /dev/null &
  for _ in {1..20}; do
    adb_listening && break
    sleep 0.5
  done
  if ! adb_listening; then
    echo "Network ADB failed to start. See $LOG_DIR/adb.log"
    exit 1
  fi
fi

# The AVD config holds the real Pixel 9 panel: 1080x2424 at 420dpi. LOWRES=1
# overrides it to a quarter of the pixels at half the density, which leaves the
# logical dp size identical (so layouts are unchanged) while making rendering,
# screencap and video encoding far cheaper. Full resolution is the default,
# since the reduced one is not faithful enough for pixel-level visual checks.
res_args=()
res_note="1080x2424 @ 420dpi"
if [[ -n "${LOWRES:-}" ]]; then
  res_args=(-skin 540x1212 -prop qemu.sf.lcd_density=210)
  res_note="540x1212 @ 210dpi (LOWRES)"
fi

# Avoid opening a second instance, including while the first is still booting.
if "$ADB" devices | grep -qE "^$DEVICE[[:space:]]+device$"; then
  echo "Emulator $DEVICE is already running."
else
  nohup "$EMULATOR" -avd "$AVD" -port "$PORT" \
    -no-window "${gpu_args[@]}" ${res_args[@]+"${res_args[@]}"} \
    -cores "$CORES" -memory "$MEMORY" -no-boot-anim -no-audio -no-snapshot -partition-size 16384 \
    > "$LOG_DIR/emulator.log" 2>&1 < /dev/null &
  emulator_pid=$!
  sleep 2
  if ! kill -0 "$emulator_pid" 2>/dev/null; then
    echo "Emulator failed to start. See $LOG_DIR/emulator.log"
    exit 1
  fi
  echo "Emulator $AVD launched as $DEVICE (headless, audio disabled)."
  echo "Renderer: $renderer"
  echo "Resolution: $res_note"
fi

# hostname -I would just as happily hand back one of the Docker bridge
# addresses, so ask the routing table which address actually faces the LAN.
LAN_IP=$(ip -4 route get 1.1.1.1 2>/dev/null | sed -n "s/.* src \\([0-9.]*\\).*/\\1/p" | head -1)
echo "Network ADB: ${LAN_IP:-LAN_ADDRESS}:5037; device: $DEVICE"
echo "ADB is accessible to reachable network clients; use a trusted LAN."
echo "Logs: $LOG_DIR"
