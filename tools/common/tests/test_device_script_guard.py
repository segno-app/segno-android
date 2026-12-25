"""Dry-run tests for every device-touching script: with a fake `adb` on PATH (nothing touches a device), a guard
rejection must abort BEFORE the first adb call (so no install, no uninstall, no pm clear).

Each script is copied into a scratch tree (same relative path, plus tools/common/apk_guard.py) so that the build
outputs of this checkout can never satisfy the guard. Scenarios per script:
  missing APKs      -> non-zero exit, 'apk_guard' on stderr, adb never called
  bogus APKs        -> same (identity check fails, or aapt is absent: both fail closed)
  production pkg    -> same, for scripts whose package comes from argv/env
A discovery test fails when a new script with adb install/uninstall/pm clear is not listed here.
Run: python3 -m unittest discover -s tools/common/tests"""
import os, pathlib, re, shutil, signal, stat, subprocess, sys, tempfile, time, unittest

REPO = pathlib.Path(__file__).resolve().parents[3]
GUARD = REPO / 'tools' / 'common' / 'apk_guard.py'
DEVICES = REPO / 'tools' / 'common' / 'devices.py'
JAVAPROPS = REPO / 'tools' / 'common' / 'javaprops.py'
STD_APP = 'app/build/outputs/apk/debug/app-debug.apk'
STD_TEST = 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'

# script -> argv (only what the script needs to get past argument parsing)
SCRIPTS = {  # every argv variant that takes a different guard path
    'tools/fx-3/device-check.py': [[p] for p in ('before', 'after', 'profile', 'player')],
    'tools/gapless/run_device.py': [['io.github.segno_app.android.ws9b']],
    'tools/sg-7a/run-shots.py': [[]],
    'tools/common/run_instrumentation.py': [['--target', 'primary', '--pkg', 'io.github.segno_app.android.dl1', '--class', 'Bat6DeepSleepDeviceTest']],
}
NO_APKS = set()   # no pm-clear-only script left
# Scripts whose package can be chosen from outside: (argv prefix replacing the package argument, env var).
EXTERNAL_PACKAGE = {
    'tools/gapless/run_device.py': lambda pkg: ([pkg], {}),
}
# Scripts that run on test roles only: the dry runs name secondary.
TARGET_ENV = {'tools/fx-3/device-check.py': 'secondary', 'tools/sg-7a/run-shots.py': 'secondary',
              'tools/common/run_instrumentation.py': 'primary'}
# Not app scripts: other applicationIds, no way to touch io.github.segno_app.android.
OUT_OF_SCOPE = {'tools/common/apk_guard.py', 'tools/common/devices.py', 'tools/common/javaprops.py', 'scripts/dhu-vm.sh',
                'tools/common/package_sweep.py',
                'tools/common/run_cleanup.py'}  # ST-1 helper: uninstall-only, isolated packages only (test_run_cleanup)
# package_sweep: uninstall-only; refusal of production packages is tested in test_nightly.PackageSweepTest  # the last one only runs tools/gapless/run_device.py (covered above)
DEVICE_PATTERN = re.compile(r"""['"]install['"]|['"]uninstall['"]|\badb\b[^\n]*\b(?:un)?install\b|pm['"],\s*['"]clear|\bpm clear\b""")
PRODUCTION = ('io.github.segno_app.android', 'io.github.segno_app.android.test')


class DeviceScriptGuardTest(unittest.TestCase):
    def run_script(self, rel, argv, apks=None, env=None, timeout=120, adb_body=None, interrupt_when=None, state=None):
        """apks: None (nothing built), 'bogus' (files exist but are not APKs) or 'stubbed' (files exist and the copied
        apk_guard accepts them: a happy-path dry run). Returns (result, adb_log, tmp_path_resolved)."""
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            log = tmp / 'adb.log'
            fake = tmp / 'bin'; fake.mkdir()
            for adb in (fake / 'adb', tmp / 'sdk' / 'platform-tools' / 'adb'):
                adb.parent.mkdir(parents=True, exist_ok=True)
                adb.write_text(adb_body.replace('LOG', str(log)) if adb_body else
                               f'#!/bin/sh\necho "$@" >> "{log}"\n[ "$3" = get-state ] && echo device\nexit 0\n')
                adb.chmod(adb.stat().st_mode | stat.S_IEXEC)
            stubs = tmp / 'stubs' / 'PIL'; stubs.mkdir(parents=True)  # a stub Pillow for scripts that import it before the guard
            (stubs / '__init__.py').write_text(''); (stubs / 'Image.py').write_text('')
            (tmp / 'tools' / 'common').mkdir(parents=True)
            shutil.copy(GUARD, tmp / 'tools' / 'common' / 'apk_guard.py')
            shutil.copy(DEVICES, tmp / 'tools' / 'common' / 'devices.py')
            shutil.copy(JAVAPROPS, tmp / 'tools' / 'common' / 'javaprops.py')
            props = tmp / 'segno-dev.properties'
            props.write_text('segno.emu.secondary=tcp:127.0.0.1:5037/emulator-5560\n')  # fake address: the fake adb ignores it
            shutil.copy(GUARD.parent / 'system_settings.py', tmp / 'tools' / 'common' / 'system_settings.py')
            shutil.copy(GUARD.parent / 'run_cleanup.py', tmp / 'tools' / 'common' / 'run_cleanup.py')  # ST-1
            shutil.copy(GUARD.parent / 'failure_text.py', tmp / 'tools' / 'common' / 'failure_text.py')  # the runner's scrub
            target = tmp / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(REPO / rel, target)
            if apks in ('bogus', 'stubbed'):
                files = [STD_APP, STD_TEST, 'app/build/outputs/apk/benchmark/app-benchmark.apk',
                         'benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk']
                for phase in ('before', 'after', 'final'):
                    files += [f'build/qa/{phase}-app.apk', f'build/qa/{phase}-test.apk', f'build/qa/follow-{phase}-app.apk',
                              f'build/qa/follow-{phase}-test.apk']
                for f in files:
                    (tmp / f).parent.mkdir(parents=True, exist_ok=True); (tmp / f).write_bytes(b'not an apk')
            if apks == 'stubbed':  # identity check replaced; every other line of apk_guard (paths, files, package rule) is real
                pg = tmp / 'tools' / 'common' / 'apk_guard.py'
                pg.write_text(pg.read_text().replace("if __name__ == '__main__':", "_check = lambda *a, **k: None\n\n\nif __name__ == '__main__':")
                              + '\n_check = lambda *a, **k: None\n')  # also after the main block for plain imports
            e = dict(os.environ, PATH=f'{fake}:{os.environ["PATH"]}', ANDROID_HOME=str(tmp / 'sdk'),
                     PYTHONPATH=str(tmp / 'stubs'), PYTHONDONTWRITEBYTECODE='1', SEGNO_PROPERTIES=str(props))
            e.pop('SEGNO_DEVICE_TARGET', None)
            if rel in TARGET_ENV:
                e['SEGNO_DEVICE_TARGET'] = TARGET_ENV[rel]
            e.update(env or {})
            cmd = ['bash', str(target)] if rel.endswith('.sh') else [sys.executable, str(target)]
            if state:   # initial files of the stateful fake adb (adb_body may use LOG.state/<namespace>_<key>)
                (tmp / 'adb.log.state').mkdir(exist_ok=True)
                for name, value in state.items():
                    (tmp / 'adb.log.state' / name).write_text(value + '\n')
            if interrupt_when:   # SIGTERM the script as soon as the fake adb has logged a line containing interrupt_when
                proc = subprocess.Popen(cmd + argv, cwd=tmp, env=e, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
                until = time.monotonic() + timeout
                while time.monotonic() < until and proc.poll() is None:
                    if log.exists() and interrupt_when in log.read_text():
                        proc.send_signal(signal.SIGTERM); break
                    time.sleep(0.05)
                try:
                    out, err = proc.communicate(timeout=60)
                finally:
                    if proc.poll() is None: proc.kill()
                r = subprocess.CompletedProcess(cmd, proc.returncode, out, err)
                files = {}
                if (tmp / 'adb.log.state').exists():
                    files = {f.name: f.read_text().strip() for f in (tmp / 'adb.log.state').iterdir()}
                return r, (log.read_text() if log.exists() else ''), files
            try:
                r = subprocess.run(cmd + argv, cwd=tmp, env=e, capture_output=True, text=True, timeout=timeout)
            except subprocess.TimeoutExpired as t:  # happy path may poll a fake adb; the log is what counts
                r = subprocess.CompletedProcess(cmd, -9, '', (t.stderr or b'').decode() if isinstance(t.stderr, bytes) else (t.stderr or ''))
            return r, (log.read_text() if log.exists() else ''), {str(f.resolve()) for f in tmp.rglob('*.apk')}

    def assert_rejected_by_guard(self, rel, r, calls, what):
        msg = f'{rel} [{what}]: rc={r.returncode} adb calls={calls!r} stderr={r.stderr[-600:]!r}'
        self.assertNotEqual(r.returncode, 0, msg)
        self.assertEqual(calls, '', msg)
        self.assertIn('apk_guard:', r.stderr, msg)  # the guard's own sys.exit message ...
        self.assertNotIn('Traceback', r.stderr, msg)  # ... not a crash that merely mentions apk_guard (NameError, ImportError)

    def variants(self, skip=()):
        return [(rel, argv) for rel in sorted(SCRIPTS) if rel not in skip for argv in SCRIPTS[rel]]

    def test_missing_apks_abort_before_any_adb_call(self):
        for rel, argv in self.variants(NO_APKS):
            with self.subTest(script=rel, argv=argv):
                r, calls, _ = self.run_script(rel, argv)
                self.assert_rejected_by_guard(rel, r, calls, 'no APKs')

    def test_unverifiable_apks_abort_before_any_adb_call(self):
        for rel, argv in self.variants(NO_APKS):
            with self.subTest(script=rel, argv=argv):
                r, calls, _ = self.run_script(rel, argv, apks='bogus')
                self.assert_rejected_by_guard(rel, r, calls, 'bogus APKs')

    def test_happy_path_installs_exactly_the_guard_checked_files(self):
        """Identity check stubbed, files present: the guard must not crash (no NameError), and every `adb install`
        must name one of the resolved APK files the guard saw -- never a second spelling."""
        for rel, argv in self.variants(NO_APKS):
            with self.subTest(script=rel, argv=argv):
                r, calls, apk_files = self.run_script(rel, argv, apks='stubbed', timeout=20)
                self.assertNotIn('apk_guard:', r.stderr, r.stderr[-800:])
                for bad in ('NameError', 'UnboundLocalError', 'AttributeError', 'ImportError'):
                    self.assertNotIn(bad, r.stderr, r.stderr[-800:])
                installs = [l.split() for l in calls.splitlines() if re.match(r'(-s \S+ )?install\b', l)]
                self.assertTrue(installs, f'no adb install happened: {calls!r} / {r.stderr[-400:]!r}')
                for words in installs:
                    self.assertIn(words[-1], apk_files, f'{rel} installed {words[-1]!r}, not a guard-resolved file')

    def test_every_install_line_uses_the_guard_returned_variable(self):
        for rel in sorted(SCRIPTS):
            for n, line in enumerate((REPO / rel).read_text().splitlines(), 1):
                if not re.search(r"""['"]install['"]|\badb\b.*\binstall\b""", line) or re.search(r"un(?:install|)['\"]?", line) and 'uninstall' in line:
                    continue
                if 'impostor_apk()' in line or line.lstrip().startswith('#'):
                    continue
                with self.subTest(script=rel, line=n):
                    self.assertNotRegex(line, r"\.apk", f'{rel}:{n} spells an APK path: {line.strip()}')
                    self.assertRegex(line, r'APP_APK|TEST_APK|BENCH_APK|\bapk\b|\$app_apk|\$test_apk', f'{rel}:{n}: {line.strip()}')

    def test_production_package_chosen_from_argv_or_env_is_rejected_before_any_adb_call(self):
        for rel, make in EXTERNAL_PACKAGE.items():
            for pkg in PRODUCTION:
                with self.subTest(script=rel, pkg=pkg):
                    argv, env = make(pkg)
                    base = SCRIPTS[rel][0]
                    argv = argv + base[len(argv):] if rel == 'tools/gapless/run_device.py' else base
                    r, calls, _ = self.run_script(rel, argv, apks='bogus', env=env)
                    self.assert_rejected_by_guard(rel, r, calls, f'pkg {pkg}')
                    self.assertIn('refusing package', r.stderr)

    RUNNER = 'tools/common/run_instrumentation.py'
    RUNNER_ARGV = ['--target', 'primary', '--pkg', 'io.github.segno_app.android.dl1', '--class', 'Bat6DeepSleepDeviceTest']

    def fake_adb(self, instrument='echo "OK (2 tests)"; exit 0', packages='', install='exit 0'):
        return ('#!/bin/sh\necho "$@" >> "LOG"\ncase "$*" in\n *get-state*) echo device;;\n *" install "*) ' + install + ';;\n'
                ' *"am instrument"*) ' + instrument + ';;\n *"pm list packages"*) printf \'' + packages + '\';;\nesac\nexit 0\n')

    def run_runner(self, **kw):
        r, calls, _ = self.run_script(self.RUNNER, self.RUNNER_ARGV, apks='stubbed', timeout=60, adb_body=self.fake_adb(**kw))
        return r, calls.splitlines()

    def test_runner_success_uninstalls_and_checks_leftovers(self):
        r, calls = self.run_runner()
        self.assertEqual(r.returncode, 0, r.stderr)
        tail = [c for c in calls if 'uninstall' in c or 'pm list packages' in c]
        self.assertEqual(len(tail), 3, calls)
        self.assertIn('pm list packages', tail[-1])  # leftover check after both uninstalls

    def test_runner_requires_rc_zero_and_the_ok_line(self):
        r, _ = self.run_runner(instrument='echo "OK (1 test)"; exit 1')
        self.assertEqual(r.returncode, 1, r.stdout)
        r, _ = self.run_runner(instrument='echo "no result"; exit 0')
        self.assertEqual(r.returncode, 1)

    def test_runner_leftover_package_fails_and_is_named(self):
        r, _ = self.run_runner(packages='package:io.github.segno_app.android.dl1.test\\n')
        self.assertEqual(r.returncode, 1)
        self.assertIn('io.github.segno_app.android.dl1.test', r.stderr)

    def test_runner_install_failure_still_cleans_up_and_checks(self):
        r, calls = self.run_runner(install='exit 1')
        self.assertEqual(r.returncode, 1)
        self.assertTrue(any('uninstall io.github.segno_app.android.dl1' in c for c in calls), calls)
        self.assertIn('pm list packages', calls[-1])
        self.assertNotIn('Traceback', r.stderr)

    def test_runner_leftover_check_failure_does_not_mask_a_failed_run(self):
        body = ('#!/bin/sh\necho "$@" >> "LOG"\ncase "$*" in\n *get-state*) echo device;;\n *"am instrument"*) echo "OK (1 test)"; exit 0;;\n'
                ' *"pm list packages"*) exit 1;;\nesac\nexit 0\n')
        r, calls, _ = self.run_script(self.RUNNER, self.RUNNER_ARGV, apks='stubbed', timeout=60, adb_body=body)
        self.assertEqual(r.returncode, 1)
        self.assertIn('leftover check failed', r.stderr)

    def test_runner_arg_refuses_every_segno_key(self):
        # The runner's own keys (role, serial, settings flag, QA-Segno login) never come from --arg.
        for key in ('segnoAllowSystemSettings', 'segnoTargetRole', 'segnoQaUrl', 'SegnoX'):
            r, calls, _ = self.run_script(self.RUNNER, self.RUNNER_ARGV + ['--arg', f'{key}=true'], apks='stubbed', timeout=60,
                                          adb_body=self.fake_adb())
            self.assertNotEqual(r.returncode, 0, key)
            self.assertIn('--arg needs KEY=VALUE', r.stderr + r.stdout, key)
            self.assertFalse(any('am instrument' in c for c in calls.splitlines()), key)

    def test_runner_requires_matching_lock_target(self):
        r, calls, _ = self.run_script(self.RUNNER, self.RUNNER_ARGV, apks='stubbed', env={'SEGNO_DEVICE_TARGET': 'secondary'})
        self.assert_rejected_by_guard(self.RUNNER, r, calls, 'target mismatch')

    def test_runner_has_a_single_whole_run_deadline(self):
        src = (REPO / self.RUNNER).read_text()
        self.assertIn('deadline = time.monotonic() + args.timeout', src)
        self.assertEqual(src.count('timeout=600'), 0)  # no per-call 600 s allowances
        self.assertIn('0 < args.timeout <= 600', src)

    def test_guard_is_top_level_before_any_try_or_cleanup(self):
        """Static backstop: the first guard call is at column 0 and precedes the first top-level try:/trap."""
        for rel in sorted(SCRIPTS):
            with self.subTest(script=rel):
                lines = (REPO / rel).read_text().splitlines()
                guard = next((i for i, l in enumerate(lines) if re.match(r'(?:\w+(?:, \w+)* = )?apk_guard\.(?:verify\w*|require_isolated)\(|(?:\w+=)?\$\(python3 tools/common/apk_guard\.py', l)), None)
                self.assertIsNotNone(guard, 'no top-level (column 0) guard call')
                cleanup = next((i for i, l in enumerate(lines) if re.match(r'try:|trap |def clean', l)), len(lines))
                self.assertLess(guard, cleanup, 'guard must precede the first top-level try:/trap/clean()')
                for l in lines:  # no second, in-try guard spelling left behind
                    self.assertNotRegex(l, r'^\s+apk_guard\.verify')

    def test_every_device_script_is_covered(self):
        found = set()
        for base in ('scripts', 'tools'):
            for f in (REPO / base).rglob('*'):
                if f.suffix in ('.py', '.sh') and f.is_file() and 'tests' not in f.parts and 'build' not in f.parts:
                    if DEVICE_PATTERN.search(f.read_text(errors='replace')):
                        found.add(str(f.relative_to(REPO)))
        missing = found - set(SCRIPTS) - OUT_OF_SCOPE
        self.assertFalse(missing, f'device scripts without a guard test (add to SCRIPTS): {sorted(missing)}')


if __name__ == '__main__':
    unittest.main()
