"""TS-2 nightly suite: the report (tools/common/nightly_report.py) and static safety checks of scripts/nightly-suite.sh."""
import json, pathlib, re, subprocess, sys, tempfile, unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'tools' / 'common'))
import nightly_report as nr  # noqa: E402

SCRIPT = (ROOT / 'scripts/nightly-suite.sh').read_text()


def rec(result, role='secondary', secs=60, failures=()):
    return {'result': result, 'role': role, 'seconds': secs + 5, 'device_seconds': secs, 'failures': [list(f) for f in failures]}


class ReportTest(unittest.TestCase):
    def test_flaky_versus_failing_and_exit_status(self):
        suite = {'A': rec('OK 3'), 'B': rec('FAIL 1/5', 'tertiary', 120, [('m1', 'java.lang.AssertionError: x')]),
                 'C': rec('ERROR rc=1', 'primary', 540, [('-', 'run failed: instrumentation exceeded the 540 s limit')]),
                 'D': rec('SKIP qa-unreachable')}
        rerun = {'B': rec('OK 5', 'secondary'), 'C': rec('FAIL 1/2', 'secondary', 60, [('m2', 'java.lang.AssertionError: y')])}
        text, rc = nr.render(suite, rerun, 'abc1234', 1800, day='2026-10-30')
        self.assertEqual(rc, 1)
        self.assertIn('commit: `abc1234`', text); self.assertIn('wall time: 30 min', text)
        self.assertIn('**FAIL**: 2 of 4 classes passed in the suite; 1 flaky (passed when rerun alone), 1 failing', text)
        failing, flaky = text.split('## Flaky')
        self.assertIn('`C` (FAIL 1/2, secondary)', failing); self.assertIn('`m2`: java.lang.AssertionError: <message withheld>', failing)   # free assertion text never reaches the report
        self.assertIn('`B` (FAIL 1/5, tertiary)', flaky); self.assertIn('`m1`: java.lang.AssertionError: <message withheld>', flaky)
        self.assertIn('device minutes: primary 9.0, secondary 4.0, tertiary 2.0', text)   # device time, rerun included
        self.assertIn('skipped (QA server unreachable): D', text)

    def test_only_flaky_passes_and_missing_results_fail(self):
        text, rc = nr.render({'B': rec('FAIL 1/5')}, {'B': rec('OK 5')}, 'abc', 60)
        self.assertEqual(rc, 0); self.assertIn('PASS with flaky classes', text)
        text, rc = nr.render(None, None, 'abc', 60, partial='--only A B')
        self.assertEqual(rc, 1); self.assertIn('ERROR', text); self.assertIn('partial run: --only A B', text)
        text, rc = nr.render({}, None, 'abc', 60, stage_error='the build failed')
        self.assertEqual(rc, 1); self.assertIn('the build failed', text)

    def test_cli_writes_the_report(self):
        with tempfile.TemporaryDirectory() as tmp:
            suite = pathlib.Path(tmp) / 'suite'; suite.mkdir()
            (suite / 'results.json').write_text(json.dumps({'A': rec('OK 1')}))
            out = pathlib.Path(tmp) / 'reports/nightly/2026-10-30.md'
            r = subprocess.run([sys.executable, '-I', str(ROOT / 'tools/common/nightly_report.py'), '--suite', str(suite),
                                '--commit', 'abc', '--wall', '61', '--out', str(out)], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr); self.assertIn('**PASS**', out.read_text())


class GreenBaseTest(unittest.TestCase):
    def test_latest_green_uses_the_machine_line_and_skips_partial_and_failed(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = pathlib.Path(tmp)
            def put(name, commit, code, partial=0):
                (d / name).write_text(f'# x\n- commit: `{commit}`\n{nr.machine_line(commit, code, partial)}\n')
            put('2026-10-25.md', 'a' * 40, 'PASS'); put('2026-10-26.md', 'b' * 40, 'PASS_FLAKY'); put('2026-10-27.md', 'c' * 40, 'FAIL')
            put('2026-10-28.md', 'd' * 40, 'ERROR'); put('2026-10-29-partial.md', 'e' * 40, 'PASS', 1); put('2026-10-30.md', 'f' * 40, 'INCOMPLETE')
            self.assertEqual(nr.latest_green(d), ('2026-10-26', 'b' * 40))
            (d / '2026-10-26.md').unlink(); self.assertEqual(nr.latest_green(d), ('2026-10-25', 'a' * 40))
            (d / '2026-10-25.md').unlink(); self.assertIsNone(nr.latest_green(d))
            self.assertIsNone(nr.latest_green(d / 'missing'))

    def test_render_writes_a_parsable_machine_line_and_incomplete_is_not_green(self):
        with tempfile.TemporaryDirectory() as tmp:
            for suite, rerun, inc, code in (({'A': rec('OK 1')}, None, (), 'PASS'), ({'B': rec('FAIL 1/5')}, {'B': rec('OK 5')}, (), 'PASS_FLAKY'),
                                            ({'A': rec('OK 1')}, None, ('suite hit its limit',), 'INCOMPLETE'),
                                            ({'B': rec('FAIL 1/5')}, None, (), 'FAIL')):
                text, _ = nr.render(suite, rerun, 'abc1234', 60, incomplete=inc)
                self.assertIn(f'- machine: commit=abc1234 result={code} partial=0', text)
                (pathlib.Path(tmp) / '2026-10-30.md').write_text(text)
                self.assertEqual(nr.latest_green(tmp) is not None, code in ('PASS', 'PASS_FLAKY'), code)

    def test_setup_error_report_and_old_format(self):
        text, rc = nr.render(None, None, 'unknown', 5, stage_error='setup error: unknown ref x')
        self.assertEqual(rc, 1); self.assertIn('setup error: unknown ref x', text)
        with tempfile.TemporaryDirectory() as tmp:
            (pathlib.Path(tmp) / '2026-10-01.md').write_text('- commit: `' + '9' * 40 + '`\n- result: **PASS**: 3 of 3\n')
            self.assertEqual(nr.latest_green(tmp), ('2026-10-01', '9' * 40))


class PreviewNightlyTest(unittest.TestCase):
    def test_no_green_nightly_fails_with_a_clear_message(self):
        import run_suite
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(SystemExit) as cm: run_suite.nightly_base(reports=pathlib.Path(tmp))
            self.assertIn('explicit base ref', str(cm.exception))
            (pathlib.Path(tmp) / '2026-10-30.md').write_text(f'{nr.machine_line("1" * 40, "PASS", 0)}\n')
            with self.assertRaises(SystemExit) as cm: run_suite.nightly_base(reports=pathlib.Path(tmp))   # commit not in this repo
            self.assertIn('not in this repository', str(cm.exception))
            head = subprocess.run(['git', 'rev-parse', 'HEAD'], cwd=ROOT, capture_output=True, text=True).stdout.strip()
            (pathlib.Path(tmp) / '2026-10-30.md').write_text(f'{nr.machine_line(head, "PASS_FLAKY", 0)}\n')
            self.assertEqual(run_suite.nightly_base(reports=pathlib.Path(tmp))[0], head)


class PackageSweepTest(unittest.TestCase):
    def test_production_packages_are_refused_before_any_adb_call(self):
        import os
        for pkg in ('io.github.segno_app.android', 'io.github.segno_app.android.test'):
            with self.subTest(pkg=pkg), tempfile.TemporaryDirectory() as tmp:
                log = pathlib.Path(tmp) / 'adb.log'
                adb = pathlib.Path(tmp) / 'adb'; adb.write_text(f'#!/bin/sh\necho "$@" >> "{log}"\nexit 0\n'); adb.chmod(0o755)
                env = dict(os.environ, PATH=f'{tmp}:{os.environ["PATH"]}', SEGNO_DEVICE_TARGET='primary')
                r = subprocess.run([sys.executable, '-I', str(ROOT / 'tools/common/package_sweep.py'), '--pkg', pkg],
                                   capture_output=True, text=True, env=env, timeout=60)
                self.assertNotEqual(r.returncode, 0, r.stderr); self.assertFalse(log.exists())
                self.assertIn('refusing', r.stderr)


class ScriptSafetyTest(unittest.TestCase):
    def test_never_pushes_schedules_or_touches_a_protected_package(self):
        code = '\n'.join(l for l in SCRIPT.splitlines() if not l.lstrip().startswith('#'))
        for bad in ('push', 'launchctl', 'crontab', 'reset --hard', 'clean -f', '--force', 'adb'):
            self.assertNotIn(bad, code, bad)
        self.assertIn('pkg=io.github.segno_app.android.nightly', code)
        self.assertIn('"-Psegno.qaLabel=Segno test NIGHTLY"', code)

    def test_locks_timeouts_and_paths(self):
        self.assertIn('"$here/with-lock.sh" nightly "$0"', SCRIPT)               # one nightly at a time
        self.assertRegex(SCRIPT, r'with-lock\.sh" gradle bash -c .*\n\s+"\$build_limit" \./gradlew --no-daemon')   # gradle lock, limit inside it
        for stage in ('git -C "$SEGNO_REPO" fetch', '"$build_limit" ./gradlew', 'run_suite.py "${suite_args', '--workers 1'):
            line = next(l for l in SCRIPT.splitlines() if stage in l and not l.lstrip().startswith('#'))
            ctx = SCRIPT[max(0, SCRIPT.index(line) - 200):SCRIPT.index(line) + len(line)]   # the gradle line is a continuation
            self.assertRegex(ctx, r'bounded (\d+|"\$\w+"|\$\(\()', stage)
        self.assertIn('wt=$SEGNO_WT_ROOT/nightly', SCRIPT)
        self.assertIn('$SEGNO_WORK_ROOT/reports/nightly/$day.md', SCRIPT)

    def test_overlap_guard_stale_lock_and_incremental_pieces_exist(self):
        for needle in ('segno-nightly.run', 'segno-nightly.stage', 'kill -0 -- -"$stage_pg"', 'worktree add -q -f', 'setup_error',
                       'package_sweep.py', '--incomplete', 'skip_log', '-trial-', 'now_start'):
            self.assertIn(needle, SCRIPT, needle)

    def test_help_and_bad_arguments_exit_without_side_effects(self):
        with tempfile.TemporaryDirectory() as tmp:
            env = {'PATH': '/usr/bin:/bin', 'HOME': tmp, 'SEGNO_LOCK_DIR': tmp, 'SEGNO_WORK_ROOT': tmp}
            r = subprocess.run(['bash', str(ROOT / 'scripts/nightly-suite.sh'), '--bogus'], capture_output=True, text=True, env=env, timeout=60)
            self.assertEqual(r.returncode, 2, r.stderr)
            r = subprocess.run(['bash', str(ROOT / 'scripts/nightly-suite.sh'), '--only'], capture_output=True, text=True, env=env, timeout=60)
            self.assertEqual(r.returncode, 2, r.stderr)
            self.assertFalse((pathlib.Path(tmp) / 'reports').exists())


if __name__ == '__main__':
    unittest.main()
