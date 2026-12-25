# Shared path helper for shell scripts. Source it:  . "$(dirname "$0")/lib/paths.sh"
#
# SEGNO_WORK_ROOT is the folder that contains segno-android (main repo), segno-android-wt (worktrees) and
# segno-android-release (preview APKs). Default: $HOME/Documents; set SEGNO_WORK_ROOT for another folder.
# Keep in sync with tools/common/paths.py.
SEGNO_WORK_ROOT=${SEGNO_WORK_ROOT:-$HOME/Documents}
SEGNO_WORK_ROOT=${SEGNO_WORK_ROOT%/}
SEGNO_REPO=$SEGNO_WORK_ROOT/segno-android                  # the main checkout (branch main)
SEGNO_WT_ROOT=$SEGNO_WORK_ROOT/segno-android-wt            # worktrees
SEGNO_RELEASE_DIR=$SEGNO_WORK_ROOT/segno-android-release   # prerelease / release APKs
# The checkout this script lives in (a worktree or the main repo), derived from the script location.
SEGNO_CHECKOUT=$(git -C "$(dirname "${BASH_SOURCE[0]:-$0}")" rev-parse --show-toplevel 2>/dev/null || true)
export SEGNO_WORK_ROOT SEGNO_REPO SEGNO_WT_ROOT SEGNO_RELEASE_DIR SEGNO_CHECKOUT

# `scripts/lib/paths.sh --print` (executed, not sourced) prints the resolved paths and changes nothing.
if [[ ${BASH_SOURCE[0]:-} == "$0" ]]; then
  for v in SEGNO_WORK_ROOT SEGNO_REPO SEGNO_WT_ROOT SEGNO_RELEASE_DIR SEGNO_CHECKOUT; do
    printf '%s=%s\n' "$v" "${!v}"
  done
fi
