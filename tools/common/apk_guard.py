"""Pre-install identity check for isolated-package device scripts.

Aborts before any device mutation unless the app APK is exactly `pkg` and the
androidTest APK is `pkg.test` instrumenting `pkg`. This keeps `adb install -r`
from ever replacing the owner's installed io.github.segno_app.android.

Rules every device script follows (FX-14):
  1. Call verify()/verify_standard()/verify_instrumentation() at module level, BEFORE the first adb call and
     OUTSIDE any try/finally whose cleanup uninstalls the package. A rejection is a SystemExit; inside a
     try/finally it would still run the cleanup and could uninstall the owner's production app.
  2. Install exactly the paths the verify functions return (they are resolved and checked), never a second spelling.
  3. Missing files, an unreadable APK or a missing aapt all fail closed (nothing installed, non-zero exit).

Device targets (tools/common/devices.py): a device is (adb server, serial), never the serial alone. Every function
takes `target=` (a role: primary | secondary | tertiary | quaternary); None means $SEGNO_DEVICE_TARGET, which
`scripts/with-lock.sh device:<role>` sets. A named/env target is resolved fail-closed (unknown or unconfigured role exits).
`system_settings=True` marks a run that changes device-wide settings (font scale, wm size, ...): refused on primary,
including when no target is named. After the run, `assert_no_segno_packages(target)` checks the resolved device.
"""
import glob, os, pathlib, re, subprocess, sys


def _version_key(path):
    """Sort build-tools directories numerically (9.0.0 < 37.0.0); non-numeric parts sort lowest."""
    name = pathlib.Path(path).parent.name
    return tuple(int(x) if x.isdigit() else -1 for x in re.split(r'[.\-]', name))


def _aapt():
    sdk = os.environ.get('ANDROID_HOME')
    found = glob.glob(os.path.join(sdk, 'build-tools/*/aapt')) if sdk else []
    found += glob.glob('/opt/homebrew/share/android-commandlinetools/build-tools/*/aapt')
    found += glob.glob(os.path.expanduser('~/Library/Android/sdk/build-tools/*/aapt'))
    if not found:
        sys.exit('apk_guard: aapt not found; refusing to install unverified APKs')
    return max(found, key=_version_key)


def _aapt_dump(*args):
    try:
        out = subprocess.run([_aapt(), 'dump', *map(str, args)], capture_output=True, check=True, timeout=30).stdout
    except (OSError, subprocess.SubprocessError) as e:
        sys.exit(f'apk_guard: cannot read {args[-1]}: {e}')
    return out.decode('utf-8', errors='replace')


def _devices():
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
    try:
        import devices
    except ImportError as e:
        sys.exit(f'apk_guard: cannot import devices.py ({e}); refusing')
    return devices


def device(target=None, system_settings=False):
    """The resolved devices.Target for `target` (default $SEGNO_DEVICE_TARGET), or None when no target is named anywhere
    and the run does not change system settings (legacy scripts: unchanged behaviour). Exits on an unknown or
    unconfigured target, and on system_settings=True for primary."""
    if target is None and not os.environ.get('SEGNO_DEVICE_TARGET') and not system_settings:
        return None
    devices = _devices()
    try:
        resolved = devices.resolve(target)
        if system_settings and resolved.name != devices.PRIMARY:
            resolved = devices.resolve(resolved.name, allow_settings=True)   # this run may use the settings-changing adb shapes
    except devices.DeviceError as e:
        sys.exit(f'apk_guard: {e}')
    if system_settings and resolved.name == devices.PRIMARY:
        sys.exit('apk_guard: refusing a system-settings-changing run on primary (the owner\'s Android Auto device); '
                 'run it under scripts/with-lock.sh device:settings-test (a configured test role)')
    return resolved


def installed_segno_packages(target, timeout=60):
    """io.github.segno_app.android* packages installed on the resolved device (read-only)."""
    devices = _devices()
    resolved = device(target)
    if resolved is None:
        sys.exit('apk_guard: no device target to check; pass target= or set SEGNO_DEVICE_TARGET')
    try:
        return devices.installed_packages(resolved, timeout=timeout)
    except (devices.DeviceError, OSError, subprocess.SubprocessError) as e:
        sys.exit(f'apk_guard: cannot list packages on {resolved.name}: {e}')


def assert_no_segno_packages(target=None, allow=(), timeout=60):
    """Exit non-zero if any io.github.segno_app.android* package other than `allow` and the protected ones is still installed
    on the resolved (server, serial) device. Call after the uninstall. Returns the (empty) leftover list."""
    left = [p for p in installed_segno_packages(target, timeout) if p not in allow and is_leftover(p)]
    if left:
        sys.exit(f'apk_guard: leftover packages on the device: {", ".join(left)}')
    return left


def is_leftover(pkg):
    """The one leftover rule for every runner and sweep: any io.github.segno_app.android* package except the protected ones
    (PROTECTED) and the owner's app (OWNER_APP, with its .test package), which may stay installed on the primary."""
    return pkg not in PROTECTED and pkg.removesuffix('.test') not in OWNER_APP


def require_isolated(pkg, target=None, system_settings=False):
    """Exit unless pkg is an isolated io.github.segno_app.android.<suffix> package. Use before any adb call that targets pkg
    (install, uninstall, pm clear), including scripts that install nothing. Returns the resolved Target (or None)."""
    resolved = device(target, system_settings)
    if isinstance(pkg, str) and pkg.removesuffix('.test') in OWNER_APP:
        sys.exit(f'apk_guard: refusing package {pkg!r}; the owner\'s app is never uninstalled or cleared by a script')
    _refuse_production(pkg, resolved)
    return resolved


# The owner's app: "Segno". It may be installed over through verify on the primary (demo installs), is never reported as a
# leftover, and scripts never uninstall or clear it (require_isolated refuses it).
OWNER_APP = frozenset({'io.github.segno_app.android'})


# Packages that may be on the owner's phone/emulator and must never be installed by a script.
# Exception: installing over the owner's app on the primary emulator, see _owner_app_ok.
PROTECTED = frozenset({'io.github.segno_app.android'})


_ISOLATED = re.compile(r'io\.github\.segno_app\.android(\.[a-z][a-z0-9_]*)+')


def _owner_app_ok(pkg, resolved):
    """The owner's app (and its .test package) may be installed over on the primary emulator only (never
    uninstalled or cleared: OWNER_APP). Needs an explicitly resolved primary Target on its own serial; a run without a named target
    (legacy scripts) never qualifies."""
    return (resolved is not None and pkg in ('io.github.segno_app.android', 'io.github.segno_app.android.test')
            and _devices().owner_app_touchable(resolved))


def _refuse_production(pkg, resolved=None):
    if not isinstance(pkg, str):
        sys.exit(f'apk_guard: refusing package {pkg!r}')
    if _owner_app_ok(pkg, resolved):
        return
    if (pkg in PROTECTED or pkg.removesuffix('.test') in PROTECTED or not _ISOLATED.fullmatch(pkg)):
        sys.exit(f'apk_guard: refusing package {pkg!r}; device scripts need an isolated io.github.segno_app.android.<suffix> package '
                 f'(never {", ".join(sorted(PROTECTED))})')


def _register(path, package, instruments=None):
    """Remember a manifest-checked APK: Target.adb('install', ...) refuses any path that is not registered (and unchanged)."""
    try:
        _devices().register_verified_apk(path, package, instruments)
    except OSError as e:
        sys.exit(f'apk_guard: cannot stat {path}: {e}')


def _resolve(apk):
    """Absolute path of an install input; missing inputs fail closed. Callers install the returned path."""
    path = pathlib.Path(apk).resolve()
    if not path.is_file():
        sys.exit(f'apk_guard: {path} does not exist; nothing installed')
    return path


def _check(apk, expected, target=None):
    m = re.search(r"^package: name='([^']+)'", _aapt_dump('badging', apk), re.M)
    if not m or m.group(1) != expected:
        sys.exit(f"apk_guard: {apk} is {m.group(1) if m else '?'}, expected {expected}; nothing installed")
    if target:
        xml = _aapt_dump('xmltree', apk, 'AndroidManifest.xml')
        # Every <instrumentation> element must target `target`; at least one must exist.
        blocks = [part.split('E: ', 1)[0] for part in xml.split('E: instrumentation')[1:]]
        targets = [(re.search(r'android:targetPackage\([^)]*\)="([^"]+)"', b) or [None, None])[1] for b in blocks]
        if not targets or any(t != target for t in targets):
            sys.exit(f"apk_guard: {apk} instruments {targets or '?'}, expected only {target}; nothing installed")


def verify(pkg, app_apk, test_apk=None, target=None, system_settings=False):
    """Exit unless the APKs exist and have the expected identities. Pass the exact paths that will be installed.
    Returns (app_path, test_path_or_None): resolved absolute Paths; install these, not the arguments.
    target / system_settings: see the module docstring (device target check, no settings changes on primary)."""
    resolved = device(target, system_settings)
    _refuse_production(pkg, resolved)
    app = _resolve(app_apk)
    _check(app, pkg)
    _register(app, pkg)
    test = None
    if test_apk is not None:
        test = _resolve(test_apk)
        _check(test, pkg + '.test', target=pkg)
        _register(test, pkg + '.test', instruments=pkg)
    return app, test


def verify_instrumentation(apk, expected_pkg, target_pkg, target=None, system_settings=False):
    """For auxiliary instrumentation APKs (e.g. the benchmark module): exact package and instrumentation target.
    Returns the resolved Path to install."""
    resolved = device(target, system_settings)
    _refuse_production(target_pkg, resolved)
    if (expected_pkg in PROTECTED and not _owner_app_ok(expected_pkg, resolved)) or expected_pkg == target_pkg:
        sys.exit(f'apk_guard: refusing expected package {expected_pkg!r}')
    path = _resolve(apk)
    _check(path, expected_pkg, target=target_pkg)
    _register(path, expected_pkg, instruments=target_pkg)
    return path


def verify_standard(pkg, base, target=None, system_settings=False):
    """Check <base>/app/build/outputs/apk debug + androidTest APKs, where <base> is the directory the script installs from.
    Both must exist. Returns (app_path, test_path)."""
    root = pathlib.Path(base) / 'app/build/outputs/apk'
    return verify(pkg, root / 'debug/app-debug.apk', root / 'androidTest/debug/app-debug-androidTest.apk',
                  target=target, system_settings=system_settings)


if __name__ == '__main__':
    # CLI for shell scripts: apk_guard.py <package> [--target <name>]  (checks the standard Gradle APK paths under the cwd)
    argv = sys.argv[1:]
    cli_target = None
    if len(argv) == 3 and argv[1] == '--target':
        argv, cli_target = argv[:1], argv[2]
    if len(argv) != 1:
        sys.exit('usage: apk_guard.py <package> [--target <name>]')
    app, test = verify_standard(argv[0], pathlib.Path.cwd(), target=cli_target)
    print(app); print(test)  # shell callers install exactly these two paths
