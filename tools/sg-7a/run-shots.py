#!/usr/bin/env python3
"""Station screenshots: Sg7aStationDeviceTest with the host handshake (g3Capture), isolated package, PNGs to build/qa/sg7a/shots, cleanup on success/failure. Run under scripts/with-lock.sh device:any-of:secondary,tertiary,quaternary."""
import os, subprocess, sys, time
from pathlib import Path
pkg = 'io.github.segno_app.android.sg7a'
deadline = time.monotonic() + 480
out = Path('build/qa/sg7a/shots'); out.mkdir(parents=True, exist_ok=True)
def adb(*args, timeout=45, check=True):
    remaining = deadline - time.monotonic()
    if remaining <= 0: raise TimeoutError('SG-7a device run exceeded 8 minutes')
    return TARGET.adb(*args, timeout=min(timeout, remaining), check=check)  # resolved (adb server, serial); output redacted
# Verify package identities before any device mutation (never overwrite io.github.segno_app.android).
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'common'))
import apk_guard
import run_cleanup
APP_APK, TEST_APK = apk_guard.verify(pkg, 'app/build/outputs/apk/debug/app-debug.apk', 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')
TARGET = apk_guard.device(os.environ.get('SEGNO_DEVICE_TARGET') or 'primary')
run_cleanup.guard(TARGET, pkg)  # ST-1: uninstall on SIGTERM/SIGHUP and after a failing finally too
try:
    adb('shell', 'am', 'force-stop', pkg, check=False)
    adb('uninstall', pkg+'.test', check=False)
    adb('uninstall', pkg, check=False)
    adb('install', '-r', str(APP_APK))
    adb('install', '-r', str(TEST_APK))
    adb('shell', 'pm', 'grant', pkg, 'android.permission.POST_NOTIFICATIONS')
    command = ['shell', 'am', 'instrument', '-w', '-r', '-e', 'g3Capture', 'true', '-e', 'class',
        sys.argv[1] if len(sys.argv)>1 else 'io.github.segno_app.android.Sg7aStationDeviceTest',
        pkg+'.test/io.github.segno_app.android.SegnoTestRunner']
    with (out/'instrumentation.txt').open('wb') as log, (out/'recording.txt').open('wb') as record_log:
        process = TARGET.popen(*command, stdout=log, stderr=subprocess.STDOUT)
        try:
            for attempt in range(960):
                if process.poll() is not None: break
                names = adb('shell','run-as',pkg,'ls','files',check=False).stdout.decode().split()
                for name in names:
                    if not name.endswith('-ready'): continue
                    shot = name.removesuffix('-ready')
                    adb('shell', 'cmd', 'statusbar', 'collapse')
                    time.sleep(.5)
                    (out/shot).write_bytes(adb('exec-out','screencap','-p').stdout)
                    adb('shell','run-as',pkg,'touch','files/'+shot+'-ack')
                    adb('shell','run-as',pkg,'rm','files/'+name)
                time.sleep(.25)
            else: raise TimeoutError('Device run exceeded max iterations')
            process.wait(timeout=10)
            print('Instrumentation exit:', process.returncode)
        finally:
            if process.poll() is None: process.kill()
            TARGET.redact_file(out/'instrumentation.txt')
    result_text = (out/'instrumentation.txt').read_text()
    for line in result_text.splitlines():
        if line.startswith(('INSTRUMENTATION_STATUS: test=', 'Tests run:', 'OK (', 'INSTRUMENTATION_RESULT:')):
            print(line)
    if 'FAILURES' in result_text or 'OK (' not in result_text: sys.exit(1)
finally:
    run_cleanup.cleaning()  # ST-1: a signal must not cut the cleanup below short
    deadline = time.monotonic() + 90
    adb('shell','input','keyevent','KEYCODE_HOME',check=False)
    adb('shell','am','force-stop',pkg,check=False)
    adb('uninstall',pkg+'.test',check=False)
    adb('uninstall',pkg,check=False)
    remaining = adb('shell', 'pm', 'list', 'packages', pkg).stdout.decode().strip()
    if remaining: raise RuntimeError('SG-7a test packages were not removed')
