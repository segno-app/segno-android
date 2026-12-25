#!/usr/bin/env bash
# Usage: scripts/with-lock.sh <gradle|device|device:<role>|device:any-test|device:any-of:<r,r>|device:settings-test> <command...>
# Serialises Gradle builds (the VM has 8 GB) and device runs across agents.
#   gradle              one lock for all Gradle builds.
#   device              = device:primary (the owner's Android Auto emulator; Android Auto tests have priority there). Its lock is
#                       segno-device.lock, the name the pre-roles script used, so old and new sessions exclude each other.
#   device:<role>       role = primary | secondary | tertiary | quaternary (see scripts/lib/devices.sh). One lock per role
#                       (segno-device-<role>.lock); the name comes from the resolved role. An empty or unknown role exits 2.
#   device:any-test     the normal choice for non-Auto device tests: every configured role (secondary, tertiary, quaternary, primary) is a
#                       normal worker. Takes the least recently used one whose lock is free and whose
#                       `adb get-state` answers `device` (a down emulator is skipped, never handed out); ties go in the order
#                       secondary, tertiary, quaternary, primary. Android Auto/DHU tests keep priority through primary's own lock
#                       (device:primary). Tests that change system settings use device:settings-test instead (never primary).
#   device:any-of:<r,r> like any-test but only over the listed roles (for example the roles that can reach the QA server).
#   device:settings-test like any-test but only the test roles (secondary, tertiary, quaternary); exits 2 if none is
#                       configured. An unconfigured role (e.g. quaternary before segno.emu.quaternary is set) is skipped.
#                       The chosen role is printed on stderr and exported as SEGNO_DEVICE_TARGET. If every candidate is down
#                       (and none is merely busy) it exits 69 instead of waiting forever; 70 if the reachability probe itself
#                       could not run (adb missing, bad configuration).
# Android Auto priority: a `device` / `device:primary` waiter registers in $SEGNO_LOCK_DIR/segno-device-primary.wanted/ (one file
# per waiting pid); while a live waiter is registered, any-test/any-of do not take primary, so a suite cannot starve it.
# The command runs with SEGNO_DEVICE_TARGET, SEGNO_DEVICE_SERIAL, ANDROID_SERIAL and (explicit server) ADB_SERVER_SOCKET set:
# a device is (adb server, serial), never the serial alone.
# The lock is a directory with the holder's PID; a lock whose holder died is taken over.
# The lock directory is $SEGNO_LOCK_DIR (default /tmp); it is created and checked before waiting, so a bad path fails fast.
# Any other plain name (e.g. `unit`) is a generic lock named segno-<name>.lock.
# Dev-host watchdog kick (EM-1): a device claim that finds tertiary/quaternary down (any-test/any-of/settings-test) starts
# `scripts/emulator-watchdog.sh --kick <role>` detached (after releasing its own lock on the role, at most once per role per run)
# and goes on at once (the down role is skipped as before). A named device:<role> claim does not kick: the watchdog never
# restarts a role whose lock is held, and that claim is about to hold it. A kick error never blocks or fails a claim. SEGNO_WATCHDOG_KICK=0 disables it.
# SEGNO_LOCK_NOWAIT=1: one acquisition attempt (with the usual stale-lock recovery); exit 75 instead of waiting if busy.
set -u
name=${1:?usage: with-lock.sh <gradle|device|device:<role>|device:any-test> <command...>}; shift
lockdir=${SEGNO_LOCK_DIR:-/tmp}
candidates=()   # lock names to try; more than one only for device:any-test / any-of / settings-test
pick=0          # 1 = choose among candidates: least recently used first, reachable only
case $name in
  gradle) candidates=(gradle) ;;
  device | device:*)
    . "$(dirname "${BASH_SOURCE[0]}")/lib/devices.sh"
    role=primary; [[ $name == device ]] || role=${name#device:}
    if [[ $role == any-test || $role == settings-test ]]; then
      roles=$(segno_device_test_roles) || exit 2   # an INVALID test-role configuration aborts instead of falling back to primary
      if [[ $role == any-test ]]; then
        roles="$roles primary"                     # primary is a normal worker too (ties: tests first)
      else
        [[ -n $roles ]] || { echo "devices: settings-test needs a configured test role (secondary, tertiary or quaternary)" >&2; exit 2; }
      fi
      pick=1
    elif [[ $role == any-of:* ]]; then
      roles=${role#any-of:}; roles=${roles//,/ }
      [[ -n ${roles// /} ]] || { echo "devices: any-of needs at least one role" >&2; exit 2; }
      for r in $roles; do [[ " $SEGNO_ROLES " == *" $r "* ]] || { echo "devices: any-of: unknown role '$r'" >&2; exit 2; }; done
      pick=1
    else
      [[ -n $role ]] || { echo "devices: empty device target" >&2; exit 2; }
      roles=$role
    fi
    for r in $roles; do ( segno_device_resolve "$r" ) >/dev/null || exit 2; done   # validate in subshells: no exports leak
    for r in $roles; do   # lock names derive from the validated role; primary keeps the pre-roles name
      if [[ $r == primary ]]; then candidates+=(device); else candidates+=("device-$r"); fi
    done ;;
  *[!A-Za-z0-9_-]*) echo "with-lock: invalid lock name '$name'" >&2; exit 2 ;;
  *) candidates=("$name") ;;   # any other plain name is a generic lock
esac
mkdir -p "$lockdir" 2>/dev/null && [[ -w $lockdir ]] || { echo "with-lock: cannot use lock dir $lockdir (SEGNO_LOCK_DIR)" >&2; exit 1; }

token="$$-$RANDOM$RANDOM-$(date +%s)"

holder_stale() {  # $1 = lock dir. Stale = its holder PID is gone (only ESRCH proves that: sandboxed agents get EPERM for another
  # session's live PID, and treating that as dead would steal live locks), or it has no pid file and is over 2 minutes old
  # (a holder that died between mkdir and writing its pid).
  local holder
  holder=$(cat "$1/pid" 2>/dev/null || true)
  if [[ -z $holder ]]; then [[ -n $(find "$1" -maxdepth 0 -mmin +2 2>/dev/null) ]]; return; fi
  python3 - "$holder" <<'PY'
import os
import sys

try:
    os.kill(int(sys.argv[1]), 0)
except ProcessLookupError:
    sys.exit(0)
except (PermissionError, ValueError):
    pass
sys.exit(1)
PY
}

pid_dead() {  # $1 = pid; true only when the process is gone (ESRCH)
  python3 - "$1" <<'PY'
import os
import sys

try:
    os.kill(int(sys.argv[1]), 0)
except ProcessLookupError:
    sys.exit(0)
except (PermissionError, ValueError):
    pass
sys.exit(1)
PY
}

wanted_dir=$lockdir/segno-device-primary.wanted
want_primary() { mkdir -p "$wanted_dir" 2>/dev/null && echo $$ > "$wanted_dir/$$"; }
unwant_primary() { rm -f "$wanted_dir/$$" 2>/dev/null; rmdir "$wanted_dir" 2>/dev/null; return 0; }
primary_wanted() {  # a live Android Auto waiter is registered (dead owners' files are dropped)
  local f pid found=1
  for f in "$wanted_dir"/*; do
    [[ -f $f ]] || continue
    pid=${f##*/}
    if pid_dead "$pid"; then rm -f "$f"; else found=0; fi
  done
  return $found
}

claim() { echo $$ > "$1/pid"; echo "$token" > "$1/token"; }

try_acquire() {  # $1 = lock dir; 0 = acquired
  local cand=$1 tomb rc=1
  if mkdir "$cand" 2>/dev/null; then claim "$cand"; return 0; fi
  holder_stale "$cand" || return 1
  # Stale recovery is serialised by a mutex directory, and the staleness is re-checked under it, so a contender that saw the
  # old (dead) holder can never delete a lock another contender has acquired since. The dead lock is renamed to a unique
  # tombstone (atomic), never removed in place.
  if ! mkdir "$cand.recover" 2>/dev/null; then
    [[ -n $(find "$cand.recover" -maxdepth 0 -mmin +1 2>/dev/null) ]] && rm -rf "$cand.recover"   # recoverer died
    return 1
  fi
  if holder_stale "$cand"; then
    tomb="$cand.stale.$$.$RANDOM"
    mv "$cand" "$tomb" 2>/dev/null && rm -rf "$tomb"
    if mkdir "$cand" 2>/dev/null; then claim "$cand"; rc=0; fi
  fi
  rm -rf "$cand.recover"
  return $rc
}

release() {  # only the owner (pid + token) removes the lock directory; a picked device leaves a last-used marker (LRU order)
  unwant_primary
  if [[ -n ${lock:-} && $(cat "$lock/token" 2>/dev/null) == "$token" && $(cat "$lock/pid" 2>/dev/null) == "$$" ]]; then
    rm -rf "$lock"
    (( pick )) && touch "${lock%.lock}.last" 2>/dev/null
  fi
  return 0
}

lru_order() {  # candidate lock names, least recently used first (never used = oldest); ties keep the configured order
  local c i=0 m
  for c in "${candidates[@]}"; do
    m=0; [[ -f $lockdir/segno-$c.last ]] && m=$(date -r "$lockdir/segno-$c.last" +%s 2>/dev/null || echo 0)
    printf '%s %s %s\n' "$m" "$i" "$c"; i=$((i + 1))
  done | sort -k1,1n -k2,2n | awk '{print $3}'
}

kicked=' '
kick_watchdog() {  # $1 = role; fire and forget, never fails (the watchdog itself rate-limits and locks); once per role per run.
  # Call it only after this run's own lock on the role is released: the watchdog never restarts a role whose lock is held.
  [[ ${SEGNO_WATCHDOG_KICK:-1} == 0 ]] && return 0
  case $1 in tertiary | quaternary) ;; *) return 0 ;; esac
  [[ $kicked == *" $1 "* ]] && return 0
  kicked="$kicked$1 "
  ( nohup bash "$here/emulator-watchdog.sh" --kick "$1" </dev/null >/dev/null 2>&1 & ) >/dev/null 2>&1
  return 0
}

role_of() { [[ $1 == device ]] && echo primary || echo "${1#device-}"; }

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
lock=
trap release EXIT   # installed before the acquisition loop: a signal while waiting or probing cleans up too
trap 'exit 143' TERM
trap 'exit 130' INT HUP
auto_waiter=0; [[ $name == device || $name == device:primary ]] && auto_waiter=1
while [[ -z $lock ]]; do
  busy=0; down=0; broken=0
  order=("${candidates[@]}")
  if (( pick )); then order=(); while read -r c; do order+=("$c"); done < <(lru_order); fi   # bash 3.2 (macOS): no mapfile
  skip_primary=0; (( pick )) && primary_wanted && skip_primary=1
  for lockname in "${order[@]}"; do   # not under SEGNO_WORK_ROOT; the lock dir can be overridden
    if (( skip_primary )) && [[ $lockname == device ]]; then busy=$((busy + 1)); continue; fi   # an Android Auto test is waiting for it
    if try_acquire "$lockdir/segno-$lockname.lock"; then
      lock=$lockdir/segno-$lockname.lock
      if (( pick )); then
        python3 -I "$here/../tools/common/devices.py" reachable "$(role_of "$lockname")" "${SEGNO_REACH_TIMEOUT:-5}" >/dev/null 2>&1; rc=$?
        if (( rc != 0 )); then
          if (( rc == 1 )); then echo "with-lock: skipping $(role_of "$lockname"): not reachable (adb get-state)" >&2; down=$((down + 1))
            kick_rc=$(role_of "$lockname")
          else echo "with-lock: skipping $(role_of "$lockname"): the reachability probe failed to run (rc=$rc)" >&2; broken=$((broken + 1)); fi
          rm -rf "$lock"; lock=
          [[ -n ${kick_rc:-} ]] && kick_watchdog "$kick_rc"; kick_rc=
          continue   # never hand out a device that is not known to be up; the lock is released at once
        fi
      fi
      break
    fi
    busy=$((busy + 1))
  done
  [[ -n $lock || -z ${SEGNO_LOCK_NOWAIT:-} ]] || { echo "with-lock: $name is busy (SEGNO_LOCK_NOWAIT)" >&2; exit 75; }
  if [[ -z $lock ]] && (( busy == 0 && down + broken > 0 )); then
    if (( broken > 0 )); then echo "with-lock: $name: the reachability probe failed to run (is adb on PATH? source scripts/lib/env.sh)" >&2; exit 70; fi
    echo "with-lock: $name: no reachable device (all candidates are down)" >&2; exit 69
  fi
  if [[ -z $lock ]]; then
    (( auto_waiter )) && want_primary
    sleep "${SEGNO_LOCK_POLL:-15}"
  fi
done
unwant_primary
unset SEGNO_LOCK_NOWAIT   # applies to this acquisition only, not to locks the command takes
if [[ $name == device || $name == device:* ]]; then
  r=${lockname#device-}; [[ $lockname == device ]] && r=primary
  segno_device_resolve "$r" >/dev/null || exit 2
  (( pick )) && echo "with-lock: using device role $r" >&2
fi
"$@"
