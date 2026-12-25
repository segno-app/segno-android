#!/usr/bin/env python3
"""Run after source scripts/lib/env.sh and the isolated QA build documented in README.md."""
import subprocess
import sys
import time
import re
import os
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = Path(os.environ.get('SEGNO_GAPLESS_OUT', ROOT / 'build/qa'))
OUT.mkdir(parents=True, exist_ok=True)
package = sys.argv[1] if len(sys.argv) > 1 else 'io.github.segno_app.android.ws9b'
test_class = sys.argv[2] if len(sys.argv) > 2 else ','.join('io.github.segno_app.android.' + c for c in ('PlaybackDeviceTest', 'PlaybackSeekReplenishDeviceTest', 'PlaybackFormatsDeviceTest'))
SERIAL = os.environ.get('ANDROID_SERIAL', 'emulator-5556')
remote = f'/sdcard/Android/data/{package}/files'

# Guard first: before any adb call (the package comes from argv) and outside the try/finally that uninstalls it.
import pathlib as _pl
sys.path.insert(0, next(str(q / 'tools' / 'common') for q in _pl.Path(__file__).resolve().parents if (q / 'tools' / 'common').is_dir()))
import apk_guard  # refuse to install anything but the isolated test package
APP_APK, TEST_APK = apk_guard.verify_standard(package, ROOT)

def adb(*args, **kwargs):
    kwargs.setdefault('check', True)
    return subprocess.run(['adb', '-s', SERIAL, *args], timeout=30, **kwargs)

activity = adb('shell', 'dumpsys', 'activity', capture_output=True, text=True).stdout
active = re.findall(r'ActiveInstrumentation\{[^{}]*\{([^/{}]+)/', activity)
competing = sorted(set(active) - {f'{package}.test'})
if competing:
    raise SystemExit('Device is in use by another instrumentation package: ' + ', '.join(competing))

log = OUT / 'ws-9b-device-test.txt'
process = None
try:
    adb('install', '-r', str(APP_APK))
    adb('install', '-r', str(TEST_APK))
    with log.open('w') as output:
        process = subprocess.Popen(['adb', '-s', SERIAL, 'shell', 'am', 'instrument', '-w', '-r',
                                    '-e', 'class', test_class,
                                    f'{package}.test/io.github.segno_app.android.SegnoTestRunner'], stdout=output, stderr=output)
        deadline = time.monotonic() + 480
        for attempt in range(960):
            if process.poll() is not None:
                break
            if time.monotonic() > deadline:
                raise SystemExit(f'Device test timed out; see {log}')
            time.sleep(0.5)
        else:
            raise SystemExit('Device test iteration limit reached')
    result = log.read_text()
    print(result)
    # Retain partial measurements on failure as well as successful captures.
    adb('pull', f'{remote}/.', str(OUT), check=False)
    if process.returncode != 0 or not re.search(r'OK \(\d+ tests?\)', result):
        raise SystemExit('Device tests failed')
finally:
    # Terminating host adb alone leaves instrumentation and playback running on the device.
    # Stop only this task's packages; other worktrees may be using the shared emulator.
    if process is not None and process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
    for command in [('input', 'keyevent', 'KEYCODE_HOME'), ('am', 'force-stop', f'{package}.test'),
                    ('am', 'force-stop', package), ('cmd', 'statusbar', 'collapse')]:
        try:
            adb('shell', *command, check=False)
        except (OSError, subprocess.SubprocessError) as error:
            print(f'Could not complete device cleanup: {type(error).__name__}', file=sys.stderr)
    # Test builds never stay installed on the shared emulator (docs/rules/devices.md).
    for installed in (f'{package}.test', package):
        try:
            adb('uninstall', installed, check=False, capture_output=True)
        except (OSError, subprocess.SubprocessError) as error:
            print(f'Could not uninstall {installed}: {type(error).__name__}', file=sys.stderr)
