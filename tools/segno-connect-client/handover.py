#!/usr/bin/env python3
"""Segno Connect handover scenarios: the emulator's Segno app and the Python test device against a LOCAL Segno.

  python3 tools/segno-connect-client/handover.py --login <file> [--build] [--segno-bin B --segno-config C] [--test Class#method]

<file> is a Java properties file with the local Segno's test account, as the emulator reaches it:
  segno.qa.url=http://10.0.2.2:4599
  segno.qa.user=…
  segno.qa.password=…
The test device signs in on the Mac side (--url, default http://127.0.0.1:4599) as a new `test` device, serves its
control port on 127.0.0.1:4611 (the emulator reaches it as 10.0.2.2:4611) and signs out at the end. The device tests
ConnectHandoverDeviceTest and ConnectOfflineDeviceTest run through run_instrumentation.py under the device lock (secondary by default), with
--system-settings (airplane mode for lost contact). Segno must run with `resume_window_minutes = 1`.

Never point this at the owner's server: only a loopback --url is accepted.
"""
import argparse
import os
import pathlib
import subprocess
import sys
import time
import urllib.parse
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(REPO / 'tools' / 'common'))
import javaprops  # noqa: E402
from segno_connect import Bot  # noqa: E402
from segno_connect.__main__ import serve  # noqa: E402

PKG = 'io.github.segno_app.android.connectqa'
CLASSES = ['ConnectHandoverDeviceTest', 'ConnectOfflineDeviceTest']
WITH_ENV = ['bash', '-c', 'source scripts/lib/env.sh >/dev/null && "$@"', 'env']   # the toolchain (adb, Gradle's JDK)


def healthy(url):
    try:
        with urllib.request.urlopen(url + '/api/v1/health', timeout=3) as r:
            return r.status == 200
    except OSError:
        return False


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('--login', required=True, help='properties file with segno.qa.url/user/password (emulator view)')
    p.add_argument('--url', default='http://127.0.0.1:4599', help='the same Segno as this Mac reaches it (loopback only)')
    p.add_argument('--control', default='127.0.0.1:4611', help='the test device\'s control port (emulator: 10.0.2.2)')
    p.add_argument('--device', default='secondary', help='device role for scripts/with-lock.sh (a test emulator)')
    p.add_argument('--build', action='store_true', help=f'build the {PKG} test APKs first')
    p.add_argument('--segno-bin', help='start this Segno binary for the run (else one must already listen at --url)')
    p.add_argument('--segno-config', help='its segno.toml (needs resume_window_minutes = 1)')
    p.add_argument('--test', help='one class or Class#method only (e.g. ConnectOfflineDeviceTest#b1_flightModePlaysCountOnceAndTheMusicBecomesLive)')
    args = p.parse_args()

    host = urllib.parse.urlsplit(args.url).hostname
    if host not in ('127.0.0.1', 'localhost', '::1'):
        sys.exit(f'handover: refusing {host}: run against a local test Segno only')
    props = javaprops.parse_file(pathlib.Path(args.login))
    user, password = props.get('segno.qa.user'), props.get('segno.qa.password')
    if not (user and password and props.get('segno.qa.url')):
        sys.exit('handover: the login file needs segno.qa.url, .user and .password')
    # These tests change Connect state on purpose: never QA-Segno. The host stays out of the message.
    if urllib.parse.urlsplit(props.get('segno.qa.url')).hostname not in ('10.0.2.2', '127.0.0.1', 'localhost', '::1'):
        sys.exit('handover: segno.qa.url in the login file is not a loopback test Segno '
                 '(10.0.2.2, 127.0.0.1, localhost, ::1): run against a local test Segno only')

    segno = None
    if args.segno_bin:
        log = open(pathlib.Path(args.segno_config).with_name('segno-handover.log'), 'w')
        env = dict(os.environ, SEGNO_CONFIG=args.segno_config)
        segno = subprocess.Popen([args.segno_bin, 'serve'], env=env, stdout=log, stderr=subprocess.STDOUT,
                                 cwd=pathlib.Path(args.segno_config).parent)
    try:
        for _ in range(60):
            if healthy(args.url):
                break
            time.sleep(0.5)
        else:
            sys.exit(f'handover: no Segno answers at {args.url}')
        if args.build:
            gradle = ['./gradlew', '-q', ':app:assembleDebug', ':app:assembleDebugAndroidTest',
                      f'-Psegno.qaApplicationId={PKG}', '-Psegno.qaLabel=Segno test connect']
            subprocess.run([*WITH_ENV, *gradle], cwd=REPO, check=True)

        bot = Bot(args.url, name='Test device (bot)', platform='test')
        bot.login(user, password)
        bot.start()
        server = serve(bot, args.control)
        port = args.control.rsplit(':', 1)[1]
        try:
            code = 0
            for test_class in ([args.test] if args.test else CLASSES):
                cmd = ['scripts/with-lock.sh', f'device:{args.device}', 'python3', 'tools/common/run_instrumentation.py',
                       '--pkg', PKG, '--class', test_class, '--qa', '--qa-file', str(pathlib.Path(args.login).resolve()),
                       '--arg', f'botControl=http://10.0.2.2:{port}', '--system-settings', '--timeout', '600']
                rc = subprocess.run([*WITH_ENV, *cmd], cwd=REPO).returncode
                print(f'handover: {test_class}: {"passed" if rc == 0 else f"FAILED (exit {rc})"}', flush=True)
                code = code or rc
        finally:
            server.shutdown()
            bot.close(release=True, logout=True)   # the test device goes offline and its token is gone
        print(f'handover: {"PASSED" if code == 0 else f"FAILED (exit {code})"}; logs build/qa/<class>-{args.device}.log')
        return code
    finally:
        if segno:
            segno.terminate()
            segno.wait(10)


if __name__ == '__main__':
    sys.exit(main())
