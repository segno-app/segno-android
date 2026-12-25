#!/usr/bin/env bash
# Usage: scripts/nightly-suite.sh [--only <Class> ...] [--ref <git ref>] [--no-fetch]
# Nightly full device suite on main (TS-2). Safe to run unattended; installs no scheduler (set one up by hand).
#  1. `git fetch origin main` in the main repo (never pushes; other worktrees' files are never touched).
#  2. Updates the dedicated worktree $SEGNO_WORK_ROOT/segno-android-wt/nightly to --ref (default origin/main), detached; it is
#     created on first use and refused if it has local changes or is not a worktree of the main repo.
#  3. Builds the isolated test APKs there (io.github.segno_app.android.nightly, label "Segno test NIGHTLY") under the gradle lock.
#  4. Runs the full suite with that tree's tools/common/run_suite.py (device locks, apk_guard and per-class timeouts as
#     always; never io.github.segno_app.android), then reruns each failing class alone once (--workers 1). run_suite first runs the
#     emulator watchdog once and sweeps stray test packages from every free role (its PREFLIGHT lines are echoed here).
#  5. Writes $SEGNO_WORK_ROOT/reports/nightly/<date>.md (tools/common/nightly_report.py): tested commit (also as a machine-
#     readable line, the base of `run_suite.py --preview nightly`), wall time, device minutes per role, result, failing vs
#     flaky classes with test method, exception type and file:line (no assertion text, see failure_text.py). No hosts, names
#     or library data. A setup error (exit 2) writes a short report too.
# --only <Class> ...  run just these classes (a trial run); the report is then <date>-partial.md and says so.
#                     A --ref trial is <date>-trial-<ref>.md, marked partial, never the night's report nor a preview base.
#                     A refused start (exit 75) appends a line to <date>-skipped.md next to the reports.
# --ref <ref>         test another commit than origin/main (trial runs of an unmerged branch); the report names the commit.
# --no-fetch          skip step 1.
# Hard limits (scripts/lib/bounded.sh): fetch 5 min, build 45 min after the gradle lock is held (the lock wait itself is capped
# at 2 h), suite 4 h, rerun 2 h (per class run_suite's 540 s). At a limit the whole process group gets TERM; the runners then
# uninstall the test packages (up to 90 s), the group gets 150 s before KILL, and a sweep removes io.github.segno_app.android.nightly from
# every configured device after any timeout. Env overrides for trials: SEGNO_NIGHTLY_{BUILD,SUITE,RERUN}_LIMIT (seconds),
# SEGNO_BOUNDED_GRACE. One nightly at a time: the generic lock `nightly` (exit 75), plus a run file with this script's pid and the
# running stage's process group, so an externally killed nightly (its lock looks stale) cannot be overlapped by the next one
# while it or its stage still lives. Exit 0 = nothing failing (flaky classes allowed), 1 = a class failed again on its rerun, a
# stage failed or timed out, 2 = usage or setup error.
set -uo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source "$here/lib/env.sh"
source "$here/lib/paths.sh"
skiplog=$SEGNO_WORK_ROOT/reports/nightly/$(date +%Y-%m-%d)-skipped.md
skip_log() {  # a refused start leaves one line for the morning (never the dated report, which may belong to the running nightly)
  mkdir -p "${skiplog%/*}" 2>/dev/null && echo "- $(date '+%H:%M') nightly not started: $1" >> "$skiplog"
}
if [[ -z ${SEGNO_NIGHTLY_LOCKED:-} ]]; then   # one nightly at a time; with-lock removes the lock on exit
  before=$(cat "$skiplog" 2>/dev/null | wc -l)
  SEGNO_NIGHTLY_LOCKED=1 SEGNO_LOCK_NOWAIT=1 "$here/with-lock.sh" nightly "$0" "$@"; rc=$?
  # 75 from with-lock itself (lock busy) leaves no line yet; 75 from the inner script already logged its reason
  if (( rc == 75 )) && (( $(cat "$skiplog" 2>/dev/null | wc -l) == before )); then skip_log "the nightly lock is held by another run"; fi
  exit "$rc"
fi
source "$here/lib/bounded.sh"
source "$here/lib/devices.sh"   # SEGNO_ROLES

only=() ref=origin/main fetch=1
while (( $# )); do
  case $1 in
    --only) shift; while (( $# )) && [[ $1 != --* ]]; do only+=("$1"); shift; done
            (( ${#only[@]} )) || { echo "nightly: --only needs at least one class" >&2; exit 2; } ;;
    --ref) ref=${2:?--ref needs a ref}; shift 2 ;;
    --no-fetch) fetch=0; shift ;;
    -h | --help) sed -n '2,27p' "$0"; exit 0 ;;
    *) echo "nightly: unknown argument $1" >&2; exit 2 ;;
  esac
done

pkg=io.github.segno_app.android.nightly
wt=$SEGNO_WT_ROOT/nightly
day=$(date +%Y-%m-%d)
report=$SEGNO_WORK_ROOT/reports/nightly/$day.md
partial=
if (( ${#only[@]} )); then report=$SEGNO_WORK_ROOT/reports/nightly/$day-partial.md; partial="--only ${only[*]}"; fi
if [[ $ref != origin/main ]]; then   # a trial of another commit is never the night's report nor a green base (partial=1, own name)
  report=$SEGNO_WORK_ROOT/reports/nightly/$day-trial-$(printf %s "$ref" | tr -c 'A-Za-z0-9._-' '_').md
  partial="--ref $ref${partial:+ $partial}"
fi
started=$(date +%s)
build_limit=${SEGNO_NIGHTLY_BUILD_LIMIT:-2700} suite_limit=${SEGNO_NIGHTLY_SUITE_LIMIT:-14400} rerun_limit=${SEGNO_NIGHTLY_RERUN_LIMIT:-7200}
notes=()      # --incomplete notes for the report
timed_out=0   # a stage hit its limit: sweep the devices before reporting

# One nightly at a time, also after an external kill: with-lock's lock holds with-lock's pid, which can die while this script and
# its stage keep running. The run file keeps this script's pid and the stage's process group; both are checked first.
runfile=${SEGNO_LOCK_DIR:-/tmp}/segno-nightly.run
export BOUNDED_STAGE_FILE=${SEGNO_LOCK_DIR:-/tmp}/segno-nightly.stage
prev=$(cat "$runfile" 2>/dev/null || true); prev_stage=$(cat "$BOUNDED_STAGE_FILE" 2>/dev/null || true)
if [[ $prev =~ ^[0-9]+$ ]] && kill -0 "$prev" 2>/dev/null && ps -p "$prev" -o command= 2>/dev/null | grep -q nightly-suite; then
  skip_log "another nightly is still running (pid $prev)"
  echo "nightly: another nightly is still running (pid $prev); not starting" >&2; exit 75
fi
# The stage file is "<pgid> <start time of its leader>" (bounded.sh). The group counts only if it is still alive AND its leader is
# either gone (a group id cannot be reused while a member lives, so the members are ours) or still the process that started at the
# recorded time; any other process with that number is a reused id: stale, ignored.
stage_pg=${prev_stage%% *}; stage_start=${prev_stage#* }
if [[ $stage_pg =~ ^[0-9]+$ && $prev_stage == *" "* ]] && kill -0 -- -"$stage_pg" 2>/dev/null; then
  now_start=$(ps -p "$stage_pg" -o lstart= 2>/dev/null | tr -s ' ' | sed 's/^ //')
  if [[ -z $now_start || $now_start == "$stage_start" ]]; then
    skip_log "a stage of an earlier nightly is still running (process group $stage_pg)"
    echo "nightly: a stage of an earlier nightly is still running (process group $stage_pg); not starting" >&2; exit 75
  fi
fi
echo $$ > "$runfile"; trap 'rm -f "$runfile"' EXIT

sweep() {  # remove the nightly package from every configured device (safety net behind run_instrumentation's own cleanup)
  local r rc out bad=0 down=()
  for r in $SEGNO_ROLES; do
    out=$(bounded 300 "$here/with-lock.sh" "device:$r" python3 -I "$here/../tools/common/package_sweep.py" --pkg "$pkg" 2>&1); rc=$?
    case $rc in
      0) ;;                    # clean
      2) if [[ $out == *usage:* || $out == *"error:"* ]]; then bad=1; echo "nightly: sweep on $r: usage error: ${out##*$'\n'}" >&2   # argparse, not "role not configured"
         fi ;;                 # else: role not configured (with-lock exit 2)
      3) down+=("$r") ;;       # device down: not verified clean
      *) bad=1; echo "nightly: sweep on $r: ${out##*$'\n'}" >&2 ;;
    esac
  done
  (( ${#down[@]} )) && notes+=("device down during the sweep, not verified clean: ${down[*]}")
  (( bad )) && notes+=("after the timeout a test package could not be removed from every device: see the sweep lines in the nightly log")
  return 0
}

finish() {  # finish <stage error or empty> [exit code overriding the report's]: write the report and exit
  (( timed_out )) && sweep
  local args=(--commit "${commit:-unknown}" --wall $(( $(date +%s) - started )) --out "$report") n
  [[ -n $partial ]] && args+=(--partial "$partial")
  for (( n = 0; n < ${#notes[@]}; n++ )); do args+=(--incomplete "${notes[n]}"); done
  if [[ -n $1 ]]; then args+=(--stage-error "$1")
  else args+=(--suite "$wt/build/qa/nightly/suite"); [[ -f $wt/build/qa/nightly/rerun/results.json ]] && args+=(--rerun "$wt/build/qa/nightly/rerun"); fi
  python3 -I "$here/../tools/common/nightly_report.py" "${args[@]}"; local rc=$?
  echo "nightly: report $report"
  exit "${2:-$rc}"
}

setup_error() { echo "nightly: $1" >&2; finish "setup error: $1" 2; }

[[ -d $SEGNO_REPO/.git ]] || setup_error "main repo not found (SEGNO_WORK_ROOT)"
if (( fetch )); then
  bounded 300 git -C "$SEGNO_REPO" fetch -q origin main || finish "git fetch failed"
fi
commit=$(git -C "$SEGNO_REPO" rev-parse --verify -q "$ref^{commit}") || setup_error "unknown ref $ref"

if [[ -e $wt ]]; then
  common=$(git -C "$wt" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)
  [[ $common == "$(git -C "$SEGNO_REPO" rev-parse --path-format=absolute --git-common-dir)" ]] ||
    setup_error "$wt exists but is not a worktree of the main repo; refusing"
  [[ -z $(git -C "$wt" status --porcelain --untracked-files=no) ]] ||
    setup_error "$wt has local changes; refusing to overwrite them"
  git -C "$wt" checkout -q --detach "$commit" || finish "checkout of the nightly worktree failed"
else
  # -f: a worktree directory deleted by hand is still registered, and `add` would refuse that path every night
  git -C "$SEGNO_REPO" worktree add -q -f --detach "$wt" "$commit" || finish "creating the nightly worktree failed"
fi
echo "nightly: testing ${commit:0:10} in the nightly worktree${partial:+ ($partial)}"
cd "$wt" || finish "nightly worktree missing"
rm -rf build/qa/nightly; mkdir -p build/qa/nightly

# The build limit starts when the gradle lock is held (another agent's long build must not fail the night); waiting for the lock
# itself is capped by the outer limit. The inner bounded runs inside the lock.
bounded $(( build_limit + 7200 )) "$wt/scripts/with-lock.sh" gradle bash -c 'source "$1"; shift; bounded "$@"' _ "$here/lib/bounded.sh" \
  "$build_limit" ./gradlew --no-daemon -q -Psegno.qaApplicationId=$pkg "-Psegno.qaLabel=Segno test NIGHTLY" \
  :app:assembleDebug :app:assembleDebugAndroidTest > build/qa/nightly/gradle.log 2>&1
rc=$?
if (( rc )); then
  tail -5 build/qa/nightly/gradle.log >&2
  (( rc == 124 )) && finish "the build exceeded its limit (build/qa/nightly/gradle.log in the nightly worktree)"
  finish "the build failed (build/qa/nightly/gradle.log in the nightly worktree)"
fi

suite_args=(--pkg $pkg --out build/qa/nightly/suite)
(( ${#only[@]} )) && suite_args+=(--only "${only[@]}")
bounded "$suite_limit" python3 -I tools/common/run_suite.py "${suite_args[@]}" > build/qa/nightly/suite.log 2>&1
suite_rc=$?
grep '^PREFLIGHT' build/qa/nightly/suite.log   # EM-1: watchdog pass and stray-package sweep before the first class
tail -1 build/qa/nightly/suite.log
if (( suite_rc == 124 )); then timed_out=1; notes+=("the suite hit its ${suite_limit} s limit and was stopped; classes that had not finished are missing from the results"); fi
if (( suite_rc != 0 && suite_rc != 1 && suite_rc != 124 )); then notes+=("the suite ended abnormally (exit $suite_rc); results.json may hold only the classes finished so far"); fi
if [[ ! -f build/qa/nightly/suite/results.json ]] && (( ${#only[@]} && suite_rc == 2 )); then   # run_suite exits 2 for an unknown --only class
  echo "nightly: $(grep -m1 'unknown class' build/qa/nightly/suite.log)" >&2
  finish "usage error: unknown class in --only (build/qa/nightly/suite.log)" 2
fi
[[ -f build/qa/nightly/suite/results.json ]] || finish "the suite ended without results (rc=$suite_rc; build/qa/nightly/suite.log)"

failing=$(python3 -I -c 'import json,sys; r=json.load(open(sys.argv[1])); print(" ".join(c for c,v in sorted(r.items()) if not v["result"].startswith(("OK","SKIP"))))' \
  build/qa/nightly/suite/results.json)
if [[ -n $failing ]] && (( ! timed_out )); then
  echo "nightly: rerunning alone: $failing"
  # shellcheck disable=SC2086  # class names have no spaces
  bounded "$rerun_limit" python3 -I tools/common/run_suite.py --pkg $pkg --workers 1 --out build/qa/nightly/rerun --only $failing > build/qa/nightly/rerun.log 2>&1
  rerun_rc=$?
  tail -1 build/qa/nightly/rerun.log
  if (( rerun_rc != 0 && rerun_rc != 1 && rerun_rc != 124 )); then notes+=("the rerun ended abnormally (exit $rerun_rc)"); fi
  if (( rerun_rc == 124 )); then timed_out=1; notes+=("the rerun hit its ${rerun_limit} s limit; classes not rerun count as failing"); fi
fi
finish ""
