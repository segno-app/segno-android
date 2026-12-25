"""System-settings gate for device scripts (docs/rules/devices.md).

Device tests and scripts never change system settings (rotation, animation scales, locale, font scale, display size,
airplane mode, Wi-Fi/mobile data, ...) on a device the owner uses: the `primary` role (the Android Auto emulator, default
`emulator-5556`). A script that must change a setting:
  1. resolves its device with `apk_guard.verify*(..., system_settings=True)` / `apk_guard.device(role, system_settings=True)`,
     which exits for `primary` and returns a `devices.Target` that may use the settings-changing adb shapes (test roles only);
  2. calls `system_settings.require_allowed(TARGET, what)` at module level, after the apk_guard call, before its first adb call
     and outside every `try/finally`: it refuses primary, a Target that was not resolved with allow_settings, and the
     protected serial / role names even if the configuration is odd (extra checks, not a replacement for the role);
  3. runs under `scripts/with-lock.sh device:settings-test` (or `device:secondary|tertiary|quaternary`; never any-test,
     which may hand out primary);
  4. records the old value and restores it in `finally`, and only if it changed it.
Scripts that run instrumentation classes which change settings through SystemSettings.kt pass `instrumentation_args(TARGET)`
(`-e segnoTargetRole/-e segnoTargetSerial`, plus `-e segnoAllowSystemSettings true` for test roles only), so those tests skip on
primary, and call `assert_not_skipped(output)` afterwards so a skipped run is not reported as a pass.

tools/common/tests/test_system_settings_guard.py fails if a script or test spells a settings change without this gate.
"""
import re, sys, time

ALLOW_ARG = 'segnoAllowSystemSettings'   # instrumentation arguments read by SystemSettings.kt
SERIAL_ARG = 'segnoTargetSerial'
ROLE_ARG = 'segnoTargetRole'
PRIMARY = 'primary'
TEST_ROLES = ('secondary', 'tertiary', 'quaternary')   # = devices.TEST_ROLES; SystemSettings.kt has its own copy
PROTECTED_SERIALS = frozenset({'emulator-5556'})   # extra check; the role is what decides


def refusal(target):
    """None when `target` (a devices.Target) may have its system settings changed, otherwise the reason. None target = a
    legacy runner that hard-codes the primary device."""
    if target is None:
        return 'this runner is not migrated to device roles: it targets primary (the owner\'s Android Auto device), never a test device'
    if target.name == PRIMARY or target.name not in TEST_ROLES:
        return f'{target.name} is not a test device; system settings are only changed on a test role, secondary/tertiary/quaternary (never primary, the owner\'s Android Auto device)'
    if target.serial in PROTECTED_SERIALS:
        return f'{target.serial} is the owner\'s Android Auto phone, whatever role it is configured as'
    if not target.allow_settings:
        return 'the device was not resolved for system-settings changes (apk_guard.device(system_settings=True))'
    return None


def require_allowed(target, what):
    """Exit (before any adb call) unless `what` may change system settings on `target`."""
    reason = refusal(target)
    if reason:
        sys.exit(f'system_settings: refusing to {what}: {reason}')


def instrumentation_args(target=None, allow_flag=True):
    """`am instrument` arguments for classes that change settings via SystemSettings.kt. The role and serial are always passed
    (so the test side can refuse primary / the protected serial itself); the allow flag only when refusal(target) is None, i.e. a test
    role resolved with allow_settings.
    target None = a legacy runner on primary: the flag is never passed; allow_flag=False passes only the role and serial."""
    args = ['-e', ROLE_ARG, target.name if target else PRIMARY,
            '-e', SERIAL_ARG, target.serial if target else sorted(PROTECTED_SERIALS)[0]]
    if allow_flag and refusal(target) is None:   # same decision as require_allowed: test role AND resolved for settings
        args += ['-e', ALLOW_ARG, 'true']
    return args


def assert_not_skipped(output, what='this run'):
    """A raw (`am instrument -r`) output with an assumption failure (status code -4) whose message is SystemSettings.kt's means
    a gated test skipped; a skipped run is not a pass."""
    if 'INSTRUMENTATION_STATUS_CODE: -4' in output and 'system settings' in output:
        sys.exit(f'system_settings: {what} skipped tests that change system settings (not a pass). Run it on a test device: '
                 f'scripts/with-lock.sh device:settings-test (never primary, the owner\'s Android Auto device).')


# ---- host-side safety net for runs that may change settings -------------------------------------------------------------
# SystemSettings.kt keeps its originals in process memory only; a crashed instrumentation process, a timeout or a killed runner
# would strand a changed setting. run_instrumentation.py --system-settings therefore snapshots these before the run and restores
# the ones that differ before it uninstalls anything. (key kinds: 'value' = settings put/delete, 'airplane'/'wifi'/'data' = the
# on/off class restored through the matching command, an absent key through settings delete; 'display' = the `wm size`
# override, restored with `wm size <WxH>` or `wm size reset` when there was none, LG-2.)
SNAPSHOT_KEYS = (('wm', 'size', 'display'), ('global', 'animator_duration_scale', 'value'), ('global', 'window_animation_scale', 'value'),
                 ('global', 'transition_animation_scale', 'value'), ('system', 'font_scale', 'value'),
                 ('global', 'airplane_mode_on', 'airplane'), ('global', 'wifi_on', 'wifi'), ('global', 'mobile_data', 'data'),
                 # TalkBack on/off (no device test changes it; kept as a safety net).
                 ('secure', 'enabled_accessibility_services', 'value'), ('secure', 'accessibility_enabled', 'value'),
                 ('secure', 'touch_exploration_enabled', 'value'))
_ON_OFF_COMMAND = {'airplane': ('cmd', 'connectivity', 'airplane-mode'), 'wifi': ('svc', 'wifi'), 'data': ('svc', 'data')}


def _read(adb, namespace, key):
    """(readable, value-or-None). `adb(*args)` returns a CompletedProcess with text output."""
    if namespace == 'wm':
        # Only a well-formed answer counts: `Physical size: WxH`, optionally `Override size: WxH`. Anything else (empty,
        # an error, a malformed override) is unreadable, so an unknown original is never inferred as "no override".
        r = adb('shell', 'wm', key)
        out = (r.stdout or '').strip()
        lines = [l.strip() for l in out.splitlines() if l.strip()]
        size = r'\d+x\d+'
        physical = [l for l in lines if re.fullmatch(rf'Physical {key}: {size}', l)]
        overrides = [l for l in lines if l.startswith('Override ')]
        if r.returncode or len(physical) != 1 or len(overrides) > 1 or len(lines) != 1 + len(overrides):
            return False, None
        if overrides and not re.fullmatch(rf'Override {key}: {size}', overrides[0]):
            return False, None
        return True, (overrides[0].split(':', 1)[1].strip() if overrides else None)
    r = adb('shell', 'settings', 'get', namespace, key)
    out = (r.stdout or '').strip()
    if r.returncode or any(bad in out for bad in ('Exception', 'Error', 'Usage')):
        return False, None
    return True, (None if out in ('', 'null') else out)


def _same(kind, now, original):
    if kind in _ON_OFF_COMMAND and now is not None and original is not None:
        return (now != '0') == (original != '0')
    return now == original


def snapshot(adb):
    """{(namespace, key, kind): value or None (absent)} for every readable key of SNAPSHOT_KEYS; unreadable ones are skipped."""
    snap = {}
    for namespace, key, kind in SNAPSHOT_KEYS:
        readable, value = _read(adb, namespace, key)
        if readable:
            snap[(namespace, key, kind)] = value
    return snap


def restore_differences(adb, snap, attempts=6, settle=lambda: time.sleep(0.5)):
    """Put back every snapshotted key that differs now; returns a list of problems (empty = all as before). Never raises for a
    single key: the remaining ones are still restored."""
    problems = []
    for (namespace, key, kind), original in (snap or {}).items():
        try:
            readable, now = _read(adb, namespace, key)
            if not readable or _same(kind, now, original):
                continue
            if kind == 'display':
                adb('shell', 'wm', key, original or 'reset')
            elif original is None:
                adb('shell', 'settings', 'delete', namespace, key)
            elif kind == 'value':
                adb('shell', 'settings', 'put', namespace, key, original)
            else:
                adb('shell', *_ON_OFF_COMMAND[kind], 'disable' if original == '0' else 'enable')
            for attempt in range(attempts):
                if _same(kind, _read(adb, namespace, key)[1], original):
                    break
                if attempt < attempts - 1:
                    settle()
            else:
                problems.append(f'{namespace}/{key} was not restored to {"absent" if original is None else original}')
        except Exception as e:   # noqa: BLE001 - one failing key must not stop the others
            problems.append(f'{namespace}/{key}: restore failed ({type(e).__name__})')
    return problems
