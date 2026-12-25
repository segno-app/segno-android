# Toolchain environment for scripts and agents. Source it:  . "$(dirname "$0")/lib/env.sh"
#
# An optional $SEGNO_WORK_ROOT/segno-env.sh holds the toolchain (JAVA_HOME, ANDROID_HOME, PATH, SEGNO_WORK_ROOT, Gradle
# sizing), so ~/.zprofile is not touched. Without SEGNO_WORK_ROOT the work root is derived from this checkout: the
# main repo's parent (worktrees share its git common dir). Without segno-env.sh it falls back to ~/.zprofile.
_segno_env_root=${SEGNO_WORK_ROOT:-}
if [[ -z $_segno_env_root ]]; then
  _segno_env_common=$(git -C "$(dirname "${BASH_SOURCE[0]:-$0}")" rev-parse --path-format=absolute --git-common-dir 2>/dev/null || true)
  [[ -n $_segno_env_common ]] && _segno_env_root=$(dirname "$(dirname "$_segno_env_common")")
fi
if [[ -n $_segno_env_root && -f $_segno_env_root/segno-env.sh ]]; then
  source "$_segno_env_root/segno-env.sh"
else
  source ~/.zprofile 2>/dev/null || true
fi
unset _segno_env_root _segno_env_common
