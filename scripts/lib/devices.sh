# Device-role helper for shell scripts. Source it:  . "$(dirname "$0")/lib/devices.sh"
# Mirror of tools/common/devices.py (a device is (adb server, serial), never the serial alone). Roles: primary (the owner's
# Android Auto emulator), secondary, tertiary, quaternary (test emulators, no fallback). See the docstring of devices.py for the configuration:
# $SEGNO_EMU_<ROLE> or the key segno.emu.<role> in the Java properties file $SEGNO_PROPERTIES (default ~/.segno-dev.properties,
# read with tools/common/javaprops.py), value `<adb server>/<serial>`; primary defaults to the default server/emulator-5556.
#
#   segno_device_resolve <role>   Exports SEGNO_DEVICE_TARGET, SEGNO_DEVICE_SERIAL, ANDROID_SERIAL and, when the role has an
#                                explicit adb server, ADB_SERVER_SOCKET. Returns 1 (message on stderr, never a value) when the
#                                role is unknown, empty, unconfigured or ambiguous.
#   segno_device_configured <role>   exit 0 if the role is configured and valid (prints nothing).
#   segno_device_test_roles       prints the configured test roles (secondary, tertiary, quaternary), in preference order.
#
# It only sets environment for the processes started afterwards; it never starts/stops/configures an adb server and never
# prints a configured value. Use it in with-lock.sh or a subshell so the exports don't leak into an interactive shell.
# The original default adb server, frozen when this file is first sourced; resolving a role never changes it for the next one.
if [[ -z ${_segno_default_frozen+x} ]]; then _segno_default_frozen=1; _segno_default_server=${ADB_SERVER_SOCKET:-}; fi
SEGNO_ROLES='primary secondary tertiary quaternary'   # = devices.ROLES
SEGNO_TEST_ROLES='secondary tertiary quaternary'     # = devices.TEST_ROLES (settings-test candidates, any-test order)
_segno_javaprops="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../tools/common" && pwd)/javaprops.py"
_segno_prop() {  # _segno_prop <key>: value from the Java properties file
  python3 -I "$_segno_javaprops" "$1" 2>/dev/null || true
}

# _segno_role_spec <role>: sets _spec_server (empty = default adb server) and _spec_serial. Return 0 = configured,
# 3 = unconfigured, 1 = invalid (message on stderr, never the value).
_segno_role_spec() {
  local role=$1 var value remote
  case $role in primary | secondary | tertiary | quaternary) ;; *) echo "devices: unknown device target '$role' (known: primary, secondary, tertiary, quaternary, any-test)" >&2; return 1 ;; esac
  var=SEGNO_EMU_$(printf '%s' "$role" | tr '[:lower:]' '[:upper:]')
  value=${!var:-}
  [[ -n $value ]] || value=$(_segno_prop "segno.emu.$role")
  _spec_server=; _spec_serial=
  if [[ -n $value ]]; then
    if [[ $value == */* ]]; then _spec_server=${value%/*}; _spec_serial=${value##*/}
    elif [[ $value == tcp:* ]]; then echo "devices: $role: the configured device needs a serial (<adb server>/<serial>)" >&2; return 1
    else _spec_serial=$value; fi
    [[ $_spec_server == local ]] && _spec_server=
    if [[ -n $_spec_server && ! $_spec_server =~ ^tcp:[A-Za-z0-9.-]+:[0-9]{1,5}$ ]]; then
      echo "devices: $role: the adb server must be tcp:<host>:<port> or local (format <adb server>/<serial>)" >&2; return 1
    fi
    if [[ ! $_spec_serial =~ ^[A-Za-z0-9._:-]+$ ]]; then echo "devices: $role: not a valid adb serial" >&2; return 1; fi
    return 0
  fi
  if [[ $role == primary ]]; then _spec_serial=emulator-5556; return 0; fi
  return 3
}

segno_device_configured() { ( _segno_role_spec "$1" ) >/dev/null 2>&1; }

segno_device_test_roles() {   # prints the configured test roles; returns 1 (message on stderr) if any test role is INVALID
  local r rc
  for r in $SEGNO_TEST_ROLES; do
    _segno_role_spec "$r" >/dev/null; rc=$?   # only sets _spec_*; an invalid configuration prints its message
    case $rc in
      0) echo "$r" ;;
      3) ;;                      # unconfigured: skipped
      *) return 1 ;;
    esac
  done
  return 0
}

segno_device_resolve() {
  local role=${1-} other rc server serial
  [[ -n $role ]] || { echo "devices: empty device target" >&2; return 1; }
  _segno_role_spec "$role"; rc=$?
  if (( rc == 3 )); then echo "devices: $role is not configured (set SEGNO_EMU_$(printf '%s' "$role" | tr '[:lower:]' '[:upper:]') or segno.emu.$role)" >&2; return 1; fi
  (( rc == 0 )) || return 1
  server=$_spec_server serial=$_spec_serial
  # Every role's configuration must be valid, and no two roles may be the same (server, serial). Done in subshells: no side effects.
  local seen="" id
  for other in $SEGNO_ROLES; do
    ( _segno_role_spec "$other" >/dev/null 2>&1 ); rc=$?
    if (( rc == 1 )); then echo "devices: the configuration of $other is invalid; refusing to resolve any role" >&2; return 1; fi
    (( rc == 0 )) || continue
    id=$( _segno_role_spec "$other" >/dev/null 2>&1; echo "${_spec_server:-$_segno_default_server}#$_spec_serial" )
    case "|$seen|" in *"|$id@"*) echo "devices: two roles resolve to the same device (adb server and serial); fix the configuration" >&2; return 1 ;; esac
    seen="$seen|$id@$other"
  done
  if [[ -z $server && -n $_segno_default_server ]]; then   # the default server must not be another role's explicit server
    for other in $SEGNO_ROLES; do
      [[ $other == "$role" ]] && continue
      if ( _segno_role_spec "$other" >/dev/null 2>&1 && [[ -n $_spec_server && $_spec_server == "$_segno_default_server" ]] ); then
        echo "devices: $role would use the default adb server, which is $other's adb server (ADB_SERVER_SOCKET); refusing" >&2; return 1
      fi
    done
  fi
  if [[ -n $server ]]; then export ADB_SERVER_SOCKET=$server
  elif [[ -n $_segno_default_server ]]; then export ADB_SERVER_SOCKET=$_segno_default_server
  else unset ADB_SERVER_SOCKET; fi
  export SEGNO_DEVICE_TARGET=$role SEGNO_DEVICE_SERIAL=$serial ANDROID_SERIAL=$serial
}
