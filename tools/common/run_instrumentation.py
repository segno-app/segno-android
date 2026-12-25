"""Run one instrumentation class as an isolated test package on the locked device role.

Usage (always under the device lock, which sets SEGNO_DEVICE_TARGET to the role it gave you):
  scripts/with-lock.sh device:any-test python3 tools/common/run_instrumentation.py \\
      --pkg io.github.segno_app.android.dl1 --class Bat6DeepSleepDeviceTest
  (Android Auto tests only: scripts/with-lock.sh device:primary ...)
Expects the standard Gradle outputs under --apk-dir (default: cwd), built with
  -Psegno.qaApplicationId=<pkg> -Psegno.qaLabel="Segno test <TASK>"  (:app:assembleDebug :app:assembleDebugAndroidTest).
Installs both APKs on the resolved (adb server, serial) device, grants POST_NOTIFICATIONS and runs the class. One
monotonic deadline (--timeout, <= 600 s) covers the whole run; a separate 90 s budget covers cleanup (Home, force-stop,
uninstalling both packages, checking that no io.github.segno_app.android* package other than the protected ones remains).
Add --system-settings for a class that changes device settings (Ca2DeviceTest, OfflineRecoveryDeviceTest, ...): test roles only. The runner
snapshots the animation scales, font scale, airplane mode and Wi-Fi/data before the run and restores any that differ before it
uninstalls (also after a crash, a timeout or SIGTERM), as a safety net behind SystemSettings.restoreAll().
SIGTERM/SIGHUP (any class) run the same cleanup before exiting (code 143/129), so a timeout above this process never leaves a
test package on the device; the caller must allow the 90 s cleanup budget before it sends KILL.
Log: build/qa/<class>-<role>.log.
Exit code 0 only when adb exited 0, the run reported OK and nothing was left behind.
"""
import argparse, os, pathlib, signal, subprocess, sys, time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import apk_guard, system_settings
import base64, failure_text, javaprops

parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
parser.add_argument('--target', default=None, help='device role (primary, secondary, tertiary, quaternary); optional, must match the lock; any-test accepts the lock\'s choice')
parser.add_argument('--pkg', required=True, help='isolated test package, io.github.segno_app.android.<suffix>')
parser.add_argument('--class', dest='test_class', required=True, help='instrumentation class (simple name or FQN)')
parser.add_argument('--runner', default='io.github.segno_app.android.SegnoTestRunner')
parser.add_argument('--apk-dir', default='.', help='checkout whose app/build/outputs/apk holds the APKs')
parser.add_argument('--system-settings', action='store_true', help='the class changes device settings (SystemSettings.kt): test roles only, passes -e segnoAllowSystemSettings true')
parser.add_argument('--timeout', type=int, default=540, help='hard limit of the instrumentation run in seconds (<= 600)')
parser.add_argument('--arg', action='append', default=[], metavar='KEY=VALUE',
                    help='an extra instrumentation argument (-e KEY VALUE), e.g. aa2Stress=true; repeatable')
parser.add_argument('--qa', action='store_true', help='pass the QA-Segno login (segno.qa.url/user/password, read now from '
                    '~/.segno-dev.properties) as base64 instrumentation arguments for SegnoQa.kt; never printed or logged')
parser.add_argument('--qa-file', default=None, metavar='FILE',
                    help='with --qa: read the three segno.qa.* keys from this properties file instead (a local test Segno, '
                    'e.g. url http://10.0.2.2:4599 for the emulator; tools/segno-connect-client/handover.py writes one)')
args = parser.parse_args()
ROLE = os.environ.get('SEGNO_DEVICE_TARGET')  # the device lock (with-lock.sh device:<role>|device:any-test) sets this
if not ROLE:
    sys.exit('apk_guard: run under scripts/with-lock.sh device:any-test (or device:<role>); SEGNO_DEVICE_TARGET is not set')
if args.target not in (None, 'any-test', ROLE):
    sys.exit(f'apk_guard: --target {args.target} does not match the locked device role (SEGNO_DEVICE_TARGET)')
if not 0 < args.timeout <= 600:
    sys.exit('apk_guard: --timeout must be 1..600 seconds')
APP_APK, TEST_APK = apk_guard.verify_standard(args.pkg, pathlib.Path(args.apk_dir), target=ROLE, system_settings=args.system_settings)
DEVICE = apk_guard.device(ROLE, system_settings=args.system_settings)
if args.system_settings: system_settings.require_allowed(DEVICE, 'run tests that change system settings')
PKG = args.pkg
CLASS = args.test_class if '.' in args.test_class else 'io.github.segno_app.android.' + args.test_class
LOG = pathlib.Path('build/qa') / f'{CLASS.rsplit(".", 1)[-1]}-{DEVICE.name}.log'

# The QA-Segno login is read here at run time, never built into an APK. Base64 keeps the values
# to the allowlist's word characters; every value and its encoding is scrubbed from what this script writes.
EXTRA_ARGS = []
for pair in args.arg:
    key, sep, value = pair.partition('=')
    # Every segno* key belongs to the runner itself (role, serial, settings flag, QA-Segno login).
    if not sep or not key.isidentifier() or key.lower().startswith('segno'):
        sys.exit(f'run_instrumentation: --arg needs KEY=VALUE (got {pair!r})')
    EXTRA_ARGS += ['-e', key, value]
SEGNO_QA_ARGS, SECRETS = [], []
if args.qa:
    props = javaprops.parse_file(pathlib.Path(args.qa_file) if args.qa_file else javaprops.default_path())
    for key, name in (('segno.qa.url', 'segnoQaUrl'), ('segno.qa.user', 'segnoQaUser'), ('segno.qa.password', 'segnoQaPassword')):
        value = props.get(key, '').strip()
        if not value:
            sys.exit(f'run_instrumentation: --qa needs {key} in {args.qa_file or "~/.segno-dev.properties"}')
        encoded = base64.b64encode(value.encode()).decode()
        SEGNO_QA_ARGS += ['-e', name, encoded]
        SECRETS += failure_text.secret_forms(value, url=key.endswith('.url'))


def scrub(text):
    """DEVICE.redact plus the QA-Segno values (an echo of an argument, a URL in an exception)."""
    text = DEVICE.redact(text)
    for secret in sorted(SECRETS, key=len, reverse=True):
        text = text.replace(secret, '<QA-Segno>')
    return text


# A class whose later methods need a fresh app process after the earlier ones (each `am instrument` starts one, so
# this is a real process death): its runs, in this order, on one install. Only when the whole class is asked for.
PROCESS_RUNS = {'io.github.segno_app.android.Of1aCatalogueDeviceTest': (('prepare',), ('afterProcessDeath', 'damagedDatabaseRebuildsAndKeepsMusic'))}
RUNS = [','.join(f'{CLASS}#{m}' for m in phase) for phase in PROCESS_RUNS[CLASS]] if CLASS in PROCESS_RUNS else [CLASS]


SNAPSHOT = None   # --system-settings: device settings before the run; restored by cleanup() before anything is uninstalled


CLEANING = False   # set once the final cleanup() starts: a TERM/HUP then must not abort it midway (it has its own budget)


def _terminated(signum, frame):
    """SIGTERM/SIGHUP (a host or nightly stage timeout) for EVERY class: unwind through `finally: cleanup()` so the test packages
    are uninstalled and the leftover check runs. A second signal while that happens is ignored (cleanup has its own budget)."""
    signal.signal(signal.SIGTERM, signal.SIG_IGN); signal.signal(signal.SIGHUP, signal.SIG_IGN)
    if CLEANING:
        return
    sys.exit(128 + signum)


signal.signal(signal.SIGTERM, _terminated); signal.signal(signal.SIGHUP, _terminated)

CLEANUP_BUDGET = 90                       # seconds, on top of --timeout: Home, force-stop, 2 uninstalls, leftover check
deadline = time.monotonic() + args.timeout  # one monotonic deadline for get-state, installs and the instrumentation run


def adb(*a, cap=60, until=None, **kw):
    """Target.adb with a timeout bounded by the run deadline (or the cleanup deadline `until`)."""
    left = (until or deadline) - time.monotonic()
    if left <= 0:
        raise RuntimeError(f'run exceeded its {args.timeout} s limit' if until is None else 'cleanup budget exhausted')
    return DEVICE.adb(*a, text=True, timeout=min(cap, left), **kw)


def step(label, started):
    print(f'[{time.monotonic() - started:6.1f}s] {label}', flush=True)


def cleanup():
    """Bounded, never raises: Home, force-stop, uninstall both packages, then the leftover check on this device."""
    until = time.monotonic() + CLEANUP_BUDGET
    problems = []
    if SNAPSHOT is not None:   # first: whatever the instrumentation (or its crash) left changed goes back before uninstalling
        try:
            problems += system_settings.restore_differences(lambda *a: adb(*a, cap=30, until=until), SNAPSHOT)
        except (RuntimeError, subprocess.SubprocessError, OSError) as e:
            problems.append(f'settings restore failed: {DEVICE.redact(str(e))}')
    for step_args in (('shell', 'input', 'keyevent', 'KEYCODE_HOME'), ('shell', 'am', 'force-stop', PKG),
                      ('uninstall', PKG + '.test'), ('uninstall', PKG)):
        try:
            adb(*step_args, cap=30, until=until)
        except (RuntimeError, subprocess.SubprocessError, OSError) as e:
            problems.append(f'cleanup {step_args[0]} failed: {DEVICE.redact(str(e))}')
    try:
        left = [p for p in devices_installed(until) if apk_guard.is_leftover(p)]
        if left:
            problems.append(f'leftover packages on {DEVICE.name}: {", ".join(left)}')
    except (RuntimeError, subprocess.SubprocessError, OSError, SystemExit) as e:
        problems.append(f'leftover check failed on {DEVICE.name}: {DEVICE.redact(str(e))}')
    return problems


def devices_installed(until):
    r = adb('shell', 'pm', 'list', 'packages', 'io.github.segno_app.android', cap=30, until=until)
    if r.returncode:
        raise RuntimeError(f'pm list packages failed (rc={r.returncode})')
    return sorted(l.split(':', 1)[1].strip() for l in r.stdout.splitlines() if l.startswith('package:io.github.segno_app.android'))


def run():
    global SNAPSHOT
    state = adb('get-state', cap=30)
    if state.stdout.strip() != 'device':
        raise RuntimeError(f'{DEVICE.name} is not ready (get-state: {DEVICE.redact(state.stdout.strip() or state.stderr.strip())!r})')
    if args.system_settings:
        SNAPSHOT = system_settings.snapshot(lambda *a: adb(*a, cap=30)); step(f'snapshot of {len(SNAPSHOT)} settings', t0)
    adb('install', '-r', str(APP_APK), cap=300, check=True); step('installed app', t0)
    adb('install', '-r', str(TEST_APK), cap=300, check=True); step('installed test apk', t0)
    adb('shell', 'pm', 'grant', PKG, 'android.permission.POST_NOTIFICATIONS')
    LOG.parent.mkdir(parents=True, exist_ok=True)
    outputs, ok = [], True
    for target in RUNS:
        try:
            run = adb('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', target, *EXTRA_ARGS, *SEGNO_QA_ARGS,
                      *system_settings.instrumentation_args(DEVICE, allow_flag=args.system_settings), f'{PKG}.test/{args.runner}', cap=args.timeout)
        except subprocess.TimeoutExpired as e:
            raise RuntimeError(f'instrumentation exceeded the {args.timeout} s limit') from e
        outputs.append(scrub(run.stdout + run.stderr))
        LOG.write_text('\n'.join(outputs)); step(f'instrumentation finished (rc={run.returncode}), log {LOG}', t0)
        system_settings.assert_not_skipped(outputs[-1], f'{CLASS}')
        print('\n'.join(l for l in outputs[-1].splitlines() if l.startswith(('INSTRUMENTATION_STATUS: test=', 'OK (', 'FAILURES', 'Tests run'))), flush=True)
        ok = ok and run.returncode == 0 and 'OK (' in outputs[-1] and 'FAILURES!!!' not in outputs[-1]   # rc 0 AND the OK line
    return ok


t0 = time.monotonic()
ok = False
print(f'target {DEVICE.describe()}; package {PKG}; class {CLASS}', flush=True)
try:
    ok = run()
except (RuntimeError, subprocess.SubprocessError, OSError) as e:  # reported below; cleanup still runs first
    print(f'run failed: {scrub(str(e))}', file=sys.stderr)
finally:
    CLEANING = True   # from here a signal is ignored: cleanup must finish (uninstall both packages) within its own budget
    signal.signal(signal.SIGTERM, signal.SIG_IGN); signal.signal(signal.SIGHUP, signal.SIG_IGN)
    problems = cleanup()   # runs after success, failure and unexpected exceptions; never masks the original failure
    step('uninstalled and checked', t0)
    for problem in problems:
        print(problem, file=sys.stderr)
if problems:
    sys.exit(1)
step(f'no leftover segno packages on {DEVICE.name}; result {"OK" if ok else "FAILED"}', t0)
sys.exit(0 if ok else 1)
