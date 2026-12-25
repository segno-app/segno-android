#!/bin/bash
set -euo pipefail

# Usage: ~/stop-devhost-emulator.sh <AVD>
# Shuts down a headless emulator started by start-devhost-emulator.sh (<name>_Tertiary = emulator-5560,
# <name>_Quaternary = emulator-5562). ALL=1 also stops Xvfb and the network adb server.
SDK="$HOME/android-sdk"
ADB="$SDK/platform-tools/adb"
AVD="${1:-}"
[[ "$AVD" =~ ^[A-Za-z0-9_]+$ ]] || { echo "usage: stop-devhost-emulator.sh <name>_Tertiary|<name>_Quaternary"; exit 2; }
case "$AVD" in
  *_Tertiary)   DEVICE=emulator-5560 ;;
  *_Quaternary) DEVICE=emulator-5562 ;;
  *) echo "usage: stop-devhost-emulator.sh <name>_Tertiary|<name>_Quaternary"; exit 2 ;;
esac
# The AVD's .ini in ~/.android/avd names its folder (path=), which may be on a shared disk.
AVD_DIR=$(sed -n "s/^path=//p" "$HOME/.android/avd/$AVD.ini" 2>/dev/null || true)

[[ -x "$ADB" ]] || { echo "adb was not found at $ADB."; exit 1; }

# pgrep -f would also match this script, whose own command line mentions the AVD
# name, so every candidate is checked by executable: only a real emulator
# process is ever signalled. Getting this wrong can hit unrelated qemu VMs.
emulator_pids() {
  local p c
  # The exact `-avd <name>` or `@<name>` argument: another AVD whose name contains this one is never matched.
  for p in $(pgrep -f -- "(-avd |@)$AVD( |\$)" 2>/dev/null); do
    c=$(ps -o comm= -p "$p" 2>/dev/null || true)
    case "$c" in qemu-system*|emulator*) echo "$p" ;; esac
  done
}

if [[ -z "$(emulator_pids)" ]]; then
  echo "No $AVD emulator is running."
else
  echo "Shutting down $DEVICE..."
  "$ADB" -s "$DEVICE" emu kill > /dev/null 2>&1 || true
  for _ in {1..20}; do
    [[ -z "$(emulator_pids)" ]] && break
    sleep 1
  done

  # The console stops answering once the emulator is wedged, so fall back to
  # signals, escalating only while something is still there.
  if [[ -n "$(emulator_pids)" ]]; then
    echo "Graceful shutdown timed out; sending TERM."
    for p in $(emulator_pids); do kill "$p" 2>/dev/null || true; done
    sleep 5
  fi
  if [[ -n "$(emulator_pids)" ]]; then
    echo "Still running; sending KILL."
    for p in $(emulator_pids); do kill -9 "$p" 2>/dev/null || true; done
    sleep 3
  fi
  if [[ -n "$(emulator_pids)" ]]; then
    echo "Could not stop: $(emulator_pids | tr "\n" " ")"
    exit 1
  fi
  echo "Emulator stopped."
fi

# A hard kill leaves these behind, and the next start then refuses with
# "Another emulator instance is running".
locks=$([[ -n "$AVD_DIR" ]] && find "$AVD_DIR" -name "*.lock" 2>/dev/null || true)
if [[ -n "$locks" ]]; then
  find "$AVD_DIR" -name "*.lock" -exec rm -rf {} + 2>/dev/null || true
  echo "Cleared stale lock files."
fi

# Xvfb and the adb server are shared and cheap, and the start script reuses a
# running Xvfb, so they stay put unless explicitly asked for.
if [[ -n "${ALL:-}" ]]; then
  for p in $(pgrep -x Xvfb 2>/dev/null); do kill "$p" 2>/dev/null || true; done
  "$ADB" kill-server > /dev/null 2>&1 || true
  echo "Also stopped Xvfb and the adb server."
fi
