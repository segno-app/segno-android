#!/usr/bin/env python3
"""Bounded FX-3 device runs; all data/credentials/art are synthetic. Source scripts/lib/env.sh first."""
import argparse
import os
import signal
from pathlib import Path
import subprocess
import time

parser = argparse.ArgumentParser()
parser.add_argument('phase', choices=['before', 'after', 'profile', 'player'])
args = parser.parse_args()
root = Path(__file__).resolve().parents[2]
out = root / 'build/qa/fx-3' / args.phase
out.mkdir(parents=True, exist_ok=True)
pkg = 'io.github.segno_app.android.fx3'
def adb(*a, check=True, timeout=60):
    result = TARGET.adb(*a, timeout=timeout)  # the resolved (adb server, serial); output is redacted
    if check and result.returncode:
        raise RuntimeError(result.stdout.decode() + result.stderr.decode())
    return result
def deadline_expired(_signal, _frame):
    raise TimeoutError('Device run exceeded 540 seconds')
signal.signal(signal.SIGALRM, deadline_expired)
signal.alarm(540)
# Guard first: before any adb call and outside the try/finally whose cleanup uninstalls the package.
import sys as _sys, pathlib as _pl
_sys.path.insert(0, next(str(q / 'tools' / 'common') for q in _pl.Path(__file__).resolve().parents if (q / 'tools' / 'common').is_dir()))
import apk_guard  # refuse to install anything but the isolated test package
with_test = args.phase == 'player'
variant = 'debug' if with_test else 'benchmark'
APP_APK, TEST_APK = apk_guard.verify(pkg, root / f'app/build/outputs/apk/{variant}/app-{variant}.apk',
                                     root / 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk' if with_test else None)
BENCH_APK = None if with_test else apk_guard.verify_instrumentation(
    root / 'benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk', 'io.github.segno_app.benchmark', pkg)
TARGET = apk_guard.device(os.environ.get('SEGNO_DEVICE_TARGET') or 'primary')  # after the guard; every adb call goes through it
import run_cleanup
run_cleanup.guard(TARGET, pkg)  # uninstall on SIGTERM/SIGHUP and after a failing finally too
# The phases leave settings alone and must run at the default font scale (read-only check) instead of silently resetting it.
old_scale = adb('shell', 'settings', 'get', 'system', 'font_scale').stdout.decode().strip()
if old_scale not in ('', 'null', '1.0', '1'):
    raise SystemExit(f'fx-3 {args.phase} needs the default system font scale, found {old_scale}; this script does not change it')
runner = None
try:
    adb('install', '-r', '-t', str(APP_APK))
    if with_test:
        test_pkg = pkg + '.test'
        adb('install', '-r', '-t', str(TEST_APK))
        component = test_pkg + '/io.github.segno_app.android.SegnoTestRunner'
        # The StrictMode lines of a player UI run: the station flow through Now Playing and the queue sheet.
        test = 'io.github.segno_app.android.Sg7aStationDeviceTest'
        extra = []
    else:
        test_pkg = 'io.github.segno_app.benchmark'
        adb('install', '-r', '-t', str(BENCH_APK))
        component = test_pkg + '/androidx.test.runner.AndroidJUnitRunner'
        test = 'io.github.segno_app.benchmark.PlatformProfile' if args.phase == 'profile' else 'io.github.segno_app.benchmark.PlatformBenchmark'
        extra = ['-e', 'androidx.benchmark.suppressErrors', 'EMULATOR', '-e', 'baseline', str(args.phase == 'after').lower()]
    adb('shell', 'pm', 'grant', pkg, 'android.permission.POST_NOTIFICATIONS')
    adb('logcat', '-c')
    with (out / 'instrumentation.txt').open('wb') as log:
        runner = TARGET.popen('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', test, *extra, component, stdout=log, stderr=subprocess.STDOUT)
        for attempt in range(1100):
            if runner.poll() is not None:
                break
            time.sleep(.5)
        else:
            raise TimeoutError('Device run exceeded bounded deadline')
        runner.wait(timeout=5)
    TARGET.redact_file(out / 'instrumentation.txt')
    adb('pull', f'/sdcard/Android/media/{test_pkg}', str(out / 'benchmark'), check=False)
    adb('pull', f'/sdcard/Android/data/{pkg}/files', str(out / 'device-files'), check=False)
    (out / 'strictmode.txt').write_bytes(adb('logcat', '-d', '-s', 'SegnoMainThread:W', '*:S').stdout)
    text = (out / 'instrumentation.txt').read_text()
    print(text[-6000:])
    assert 'OK (' in text and 'FAILURES' not in text, 'Instrumentation failed; see evidence'
finally:
    run_cleanup.cleaning()
    signal.alarm(0)
    if runner is not None and runner.poll() is None:
        runner.kill()
    TARGET.redact_file(out / 'instrumentation.txt')  # scrub on every path, including exceptions
    cleanup = []
    cleanup.append(('shell', 'input', 'keyevent', 'KEYCODE_HOME'))
    for package in [pkg, pkg + '.test', 'io.github.segno_app.benchmark']:
        cleanup.extend([('shell', 'am', 'force-stop', package), ('uninstall', package)])
    for command in cleanup:
        try:
            adb(*command, check=False, timeout=5)
        except subprocess.TimeoutExpired:
            print('Cleanup adb timeout:', command[:3])
