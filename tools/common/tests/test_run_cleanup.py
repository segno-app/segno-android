"""tools/common/run_cleanup.py: exit-path cleanup of device-runner scripts.
Run: python3 -m unittest discover -s tools/common/tests"""
import os, pathlib, re, signal, subprocess, sys, textwrap, unittest

REPO = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / 'tools' / 'common'))
import run_cleanup  # noqa: E402


class FakeTarget:
    def __init__(self, fail_on=()):
        self.calls, self.fail_on = [], fail_on

    def adb(self, *args, timeout=None, check=True):
        self.calls.append(args)
        if args[0] in self.fail_on:
            raise subprocess.TimeoutExpired(list(args), timeout)


class RunCleanupTest(unittest.TestCase):
    def test_every_step_runs_even_when_one_fails(self):
        t = FakeTarget(fail_on=('shell',))
        failed = run_cleanup.cleanup(t, 'io.github.segno_app.android.pf10c')
        self.assertEqual([('shell', 'am', 'force-stop', 'io.github.segno_app.android.pf10c'), ('uninstall', 'io.github.segno_app.android.pf10c.test'),
                          ('uninstall', 'io.github.segno_app.android.pf10c')], t.calls)
        self.assertEqual(1, len(failed))

    def test_protected_packages_are_refused(self):
        for pkg in ('io.github.segno_app.android', 'io.github.segno_app.android.test', 'com.other',
                    'io.github.segno_app.android.x.test', ''):
            with self.assertRaises(ValueError):
                run_cleanup.cleanup(FakeTarget(), pkg)
            with self.assertRaises(SystemExit):
                run_cleanup.guard(FakeTarget(), pkg)

    def test_sigterm_runs_finally_and_the_atexit_uninstall(self):
        """A script killed with SIGTERM mid-run still runs its finally and the atexit pass (before ST-1 it just died)."""
        script = textwrap.dedent(f'''
            import os, signal, sys, time
            sys.path.insert(0, {str(REPO / 'tools' / 'common')!r})
            import run_cleanup
            class T:
                def adb(self, *a, timeout=None, check=True): print('adb', *a, flush=True)
            run_cleanup.guard(T(), 'io.github.segno_app.android.st1')
            try:
                print('running', flush=True)
                time.sleep(30)
            finally:
                print('finally', flush=True)
        ''')
        p = subprocess.Popen([sys.executable, '-c', script], stdout=subprocess.PIPE, text=True)
        self.assertEqual('running', p.stdout.readline().strip())
        p.send_signal(signal.SIGTERM)
        out, _ = p.communicate(timeout=20)
        self.assertEqual(128 + signal.SIGTERM, p.returncode)
        self.assertEqual(['finally', 'adb shell am force-stop io.github.segno_app.android.st1', 'adb uninstall io.github.segno_app.android.st1.test',
                          'adb uninstall io.github.segno_app.android.st1'], out.strip().splitlines())

    def _run(self, body, sig=None, wait='running'):
        script = textwrap.dedent(f'''
            import os, signal, sys, time
            sys.path.insert(0, {str(REPO / 'tools' / 'common')!r})
            import run_cleanup
            class T:
                def adb(self, *a, timeout=None, check=True): print('adb', *a, flush=True)
            signal.signal(signal.SIGHUP, signal.SIG_DFL)  # nohup and some CI runners start a process with it ignored
            run_cleanup.guard(T(), 'io.github.segno_app.android.st1')
        ''') + textwrap.dedent(body)
        p = subprocess.Popen([sys.executable, '-c', script], stdout=subprocess.PIPE, text=True)
        self.assertEqual(wait, p.stdout.readline().strip())
        if sig:
            p.send_signal(sig)
        out, _ = p.communicate(timeout=30)
        return p.returncode, out.strip().splitlines()

    UNINSTALLS = ['adb shell am force-stop io.github.segno_app.android.st1', 'adb uninstall io.github.segno_app.android.st1.test', 'adb uninstall io.github.segno_app.android.st1']

    def test_sighup_runs_finally_and_the_uninstall(self):
        rc, lines = self._run("""
            try:
                print('running', flush=True); time.sleep(30)
            finally:
                run_cleanup.cleaning(); print('finally', flush=True)
        """, signal.SIGHUP)
        self.assertEqual(128 + signal.SIGHUP, rc)
        self.assertEqual(['finally'] + self.UNINSTALLS, lines)

    def test_signal_during_finally_does_not_skip_the_restore(self):
        """The restores in `finally` (font scale, battery) run to the end although a signal arrives while they run."""
        for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
            rc, lines = self._run("""
                try:
                    pass
                finally:
                    run_cleanup.cleaning()
                    print('running', flush=True)
                    time.sleep(1)
                    print('restore', flush=True)
            """, sig)
            self.assertEqual(0, rc, sig)
            self.assertEqual(['restore'] + self.UNINSTALLS, lines, sig)

    def test_raise_in_finally_still_uninstalls(self):
        rc, lines = self._run("""
            try:
                print('running', flush=True)
            finally:
                run_cleanup.cleaning()
                raise RuntimeError('adb timed out')
        """, None)
        self.assertNotEqual(0, rc)
        self.assertEqual(self.UNINSTALLS, [l for l in lines if l.startswith('adb')])

    def test_nonzero_adb_results_are_reported(self):
        class R:
            def __init__(self, rc, out=b''): self.returncode, self.stdout, self.stderr = rc, out, b''

        class T:
            def adb(self, *a, **k):
                if a[0] == 'shell': return R(0)
                if a[1].endswith('.test'): return R(1, b'Failure [DELETE_FAILED_INTERNAL_ERROR]')
                return R(1, b'error: device offline')
        self.assertEqual(['uninstall io.github.segno_app.android.st1: rc=1'], run_cleanup.cleanup(T(), 'io.github.segno_app.android.st1'))

    def test_device_scripts_with_a_role_target_use_the_guard(self):
        scripts = sorted(
            p for p in (REPO / 'tools').rglob('*.py')
            if 'common' not in p.relative_to(REPO / 'tools').parts
            and re.search(r'\bapk_guard\.device\(', p.read_text())
        )
        self.assertTrue(scripts, 'expected at least one role-target device script under tools/')
        for script in scripts:
            with self.subTest(script=str(script.relative_to(REPO))):
                self.assertIn('run_cleanup.guard(', script.read_text())


if __name__ == '__main__':
    unittest.main()
