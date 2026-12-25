#!/usr/bin/env python3
"""Remove an isolated test package (and its .test package) from the locked device role, then run the leftover check.

Usage: scripts/with-lock.sh device:<role> python3 -I tools/common/package_sweep.py --pkg io.github.segno_app.android.<suffix>
       scripts/with-lock.sh device:<role> python3 -I tools/common/package_sweep.py --all-stray
--all-stray (EM-1, run_suite.py before the first class): removes every isolated io.github.segno_app.android.<suffix>[.test] package on
the role (a stray left by an earlier run; nobody else holds the lock, so no live test owns it) and prints
`sweep: removed <pkgs> on <role>` or `sweep: nothing stray on <role>`. Never io.github.segno_app.android or its
.test package (apk_guard.PROTECTED). Never the primary role (the owner uses it without a lock): refused.
Used by scripts/nightly-suite.sh after a stage hit its time limit, as a safety net behind run_instrumentation.py's own
cleanup. Refuses io.github.segno_app.android (apk_guard). Exit 0 = nothing left, 1 = something is still
installed or the cleanup failed, 3 = the device is not reachable (nothing could be installed there either).
"""
import argparse, os, pathlib, subprocess, sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import apk_guard


def strays(installed):
    """The packages --all-stray removes, .test packages first: isolated test packages only (devices.is_test_package), never a
    protected one or its .test package (apk_guard.PROTECTED), never the owner's app (apk_guard.OWNER_APP)."""
    devices = apk_guard._devices()
    keep = lambda pkg: (pkg.removesuffix('.test') in apk_guard.PROTECTED | apk_guard.OWNER_APP or not devices.is_test_package(pkg)
                        or not pkg.startswith('io.github.segno_app.android.'))
    picked = [pkg for pkg in installed if not keep(pkg)]
    return sorted(picked, key=lambda pkg: (not pkg.endswith('.test'), pkg))


def sweep_all(role):
    if role == 'primary':
        print('sweep: primary is never swept (the owner uses it without a lock)')
        return 0
    dev = apk_guard.device(role)
    try:
        if dev.adb('get-state', text=True, timeout=30).stdout.strip() != 'device':
            print(f'sweep: {dev.name} is not reachable; skipped')
            return 3
        picked = strays(apk_guard.installed_segno_packages(role))
        for pkg in picked:
            apk_guard.require_isolated(pkg, role)   # exits on anything protected (belt and braces behind strays())
            dev.adb('shell', 'am', 'force-stop', pkg, text=True, timeout=30)
            dev.adb('uninstall', pkg, text=True, timeout=60)
        left = set(strays(apk_guard.installed_segno_packages(role)))
    except (subprocess.SubprocessError, OSError, apk_guard._devices().DeviceError) as e:
        print(f'sweep: {dev.name}: {dev.redact(str(e))}')
        return 1
    removed = [pkg for pkg in picked if pkg not in left]
    print(f'sweep: removed {", ".join(removed)} on {dev.name}' if removed else f'sweep: nothing stray on {dev.name}')
    if left:
        print(f'sweep: still installed on {dev.name}: {", ".join(sorted(left))}')
        return 1
    return 0


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument('--pkg')
    g.add_argument('--all-stray', action='store_true', help='remove every isolated test package on the role')
    a = p.parse_args(argv)
    if a.all_stray:
        role = os.environ.get('SEGNO_DEVICE_TARGET')
        if not role:
            sys.exit('apk_guard: run under scripts/with-lock.sh device:<role>; SEGNO_DEVICE_TARGET is not set')
        return sweep_all(role)
    base = a.pkg.removesuffix('.test')
    if base in apk_guard.PROTECTED:   # a sweep never touches the protected packages, also on primary
        sys.exit(f'apk_guard: refusing package {a.pkg!r}; the sweep removes isolated test packages only')
    role = os.environ.get('SEGNO_DEVICE_TARGET')
    if not role:
        sys.exit('apk_guard: run under scripts/with-lock.sh device:<role>; SEGNO_DEVICE_TARGET is not set')
    dev = apk_guard.require_isolated(a.pkg, role)
    try:
        if dev.adb('get-state', text=True, timeout=30).stdout.strip() != 'device':
            print(f'sweep: {dev.name} is not reachable; skipped')
            return 3
        for pkg in (a.pkg + '.test', a.pkg):
            dev.adb('shell', 'am', 'force-stop', pkg, text=True, timeout=30)
            dev.adb('uninstall', pkg, text=True, timeout=60)
        left = [x for x in apk_guard.installed_segno_packages(role) if apk_guard.is_leftover(x)]
    except (subprocess.SubprocessError, OSError, apk_guard._devices().DeviceError) as e:
        print(f'sweep: {dev.name}: {dev.redact(str(e))}')
        return 1
    if left:
        print(f'sweep: leftover packages on {dev.name}: {", ".join(left)}')
        return 1
    print(f'sweep: no leftover segno packages on {dev.name}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
