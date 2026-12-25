# Source it:  . scripts/lib/bounded.sh      (TS-2, used by scripts/nightly-suite.sh)
#
# bounded <seconds> <command...>
#   Runs the command in its own process group. At the limit the WHOLE group gets TERM and is then given
#   $SEGNO_BOUNDED_GRACE seconds (default 150) to end by itself: run_instrumentation.py needs up to 90 s to restore settings,
#   uninstall both packages and run its leftover check after a TERM, and a killed runner would leave the test package on the
#   device. Only when a member of the group is still alive after the grace is the group KILLed (`kill -0 -- -pgid` looks at
#   the group, not at the leader: the leader usually dies at TERM at once while its runners are still cleaning up).
#   bounded returns after the whole group is gone. Exit status: the command's, or 124 when the limit was hit.
#   When the command itself ends in time but a detached member of its group is still alive, that member gets
#   $SEGNO_BOUNDED_MEMBER_WAIT seconds (default 30) and is then stopped the same way (TERM, grace, KILL); the command's status is kept.
#   If $BOUNDED_STAGE_FILE is set, "<pgid> <leader start time>" is written there while the stage runs (removed afterwards), so a later
#   nightly can see that a stage of an externally killed run is still going.
bounded() {
  local secs=$1; shift
  local grace=${SEGNO_BOUNDED_GRACE:-150} flag
  flag=$(mktemp "${TMPDIR:-/tmp}/segno-bounded.XXXXXX") || return 1
  set -m; "$@" & local pid=$!; set +m
  [[ -n ${BOUNDED_STAGE_FILE:-} ]] && echo "$pid $(ps -p "$pid" -o lstart= 2>/dev/null | tr -s ' ' | sed 's/^ //')" > "$BOUNDED_STAGE_FILE"
  (   # watchdog: polls every few seconds and ends by itself once the whole group is gone (no sleeping child left to kill)
    end=$(( SECONDS + secs ))
    while kill -0 -- -"$pid" 2>/dev/null; do
      if (( SECONDS >= end )); then
        echo "bounded: '$1' exceeded ${secs} s; stopping it (cleanup budget ${grace} s)" >&2
        echo 1 > "$flag"
        kill -TERM -- -"$pid" 2>/dev/null
        stop=$(( SECONDS + grace ))
        while (( SECONDS < stop )) && kill -0 -- -"$pid" 2>/dev/null; do sleep 1; done
        if kill -0 -- -"$pid" 2>/dev/null; then
          echo "bounded: processes of '$1' still alive after ${grace} s; killing the group" >&2
          kill -KILL -- -"$pid" 2>/dev/null
        fi
        break
      fi
      sleep "${SEGNO_BOUNDED_POLL:-5}"
    done
  ) &
  local dog=$!
  wait "$pid"; local rc=$?
  if [[ ! -s $flag ]] && kill -0 -- -"$pid" 2>/dev/null; then   # leader done, group members linger: bounded wait, not the full limit
    kill "$dog" 2>/dev/null; wait "$dog" 2>/dev/null
    local until=$(( SECONDS + ${SEGNO_BOUNDED_MEMBER_WAIT:-30} ))
    while (( SECONDS < until )) && kill -0 -- -"$pid" 2>/dev/null; do sleep 1; done
    if kill -0 -- -"$pid" 2>/dev/null; then
      echo "bounded: members of '$1' still running after the command ended; stopping them (cleanup budget ${grace} s)" >&2
      kill -TERM -- -"$pid" 2>/dev/null
      until=$(( SECONDS + grace ))
      while (( SECONDS < until )) && kill -0 -- -"$pid" 2>/dev/null; do sleep 1; done
      kill -0 -- -"$pid" 2>/dev/null && { echo "bounded: killing the group" >&2; kill -KILL -- -"$pid" 2>/dev/null; }
    fi
  fi
  wait "$dog" 2>/dev/null
  [[ -n ${BOUNDED_STAGE_FILE:-} ]] && rm -f "$BOUNDED_STAGE_FILE"
  [[ -s $flag ]] && rc=124
  rm -f "$flag"
  return $rc
}
