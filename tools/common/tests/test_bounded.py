"""TS-2: scripts/lib/bounded.sh waits for the stage's cleanup, kills only after the grace, and run_instrumentation cleans up on TERM."""
import pathlib, re, subprocess, tempfile, time, unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
BOUNDED = ROOT / 'scripts/lib/bounded.sh'


def run_bounded(body, secs, grace, tmp):
    env = {'PATH': '/usr/bin:/bin:/usr/sbin', 'HOME': tmp, 'TMPDIR': tmp, 'SEGNO_BOUNDED_GRACE': str(grace), 'SEGNO_BOUNDED_POLL': '1'}
    t = time.time()
    r = subprocess.run(['bash', '-c', f'source {BOUNDED}; bounded {secs} bash -c {body!r}; echo rc=$?'], capture_output=True, text=True,
                       env=env, timeout=60)
    return r, time.time() - t


class BoundedTest(unittest.TestCase):
    def test_leader_dies_at_term_but_a_cleanup_member_finishes_before_return(self):
        # The leader dies at TERM at once; a member of the group needs ~3 s of "cleanup" (like run_instrumentation's uninstall).
        with tempfile.TemporaryDirectory() as tmp:
            marker = pathlib.Path(tmp) / 'cleaned'
            body = f'(trap "sleep 3; echo done > {marker}; exit 0" TERM; while :; do sleep 1; done) & sleep 60'
            r, took = run_bounded(body, 2, 20, tmp)
            self.assertIn('rc=124', r.stdout, r.stderr)
            self.assertTrue(marker.exists(), 'bounded returned before the group finished its cleanup')
            self.assertLess(took, 15)
            self.assertNotIn('killing the group', r.stderr)

    def test_a_group_that_ignores_term_is_killed_after_the_grace(self):
        with tempfile.TemporaryDirectory() as tmp:
            r, took = run_bounded('trap "" TERM; while :; do sleep 1; done', 1, 4, tmp)
            self.assertIn('rc=124', r.stdout, r.stderr); self.assertIn('killing the group', r.stderr)
            self.assertLess(took, 20)

    def test_normal_exit_status_is_kept(self):
        with tempfile.TemporaryDirectory() as tmp:
            r, _ = run_bounded('exit 7', 30, 5, tmp); self.assertIn('rc=7', r.stdout)
            r, _ = run_bounded('exit 0', 30, 5, tmp); self.assertIn('rc=0', r.stdout)


class DetachedMemberTest(unittest.TestCase):
    def test_a_member_left_behind_after_the_command_ends_is_stopped_after_a_short_wait(self):
        with tempfile.TemporaryDirectory() as tmp:
            env = {'PATH': '/usr/bin:/bin:/usr/sbin', 'HOME': tmp, 'TMPDIR': tmp, 'SEGNO_BOUNDED_GRACE': '3',
                   'SEGNO_BOUNDED_POLL': '1', 'SEGNO_BOUNDED_MEMBER_WAIT': '2'}
            t = time.time()
            r = subprocess.run(['bash', '-c', f'source {BOUNDED}; bounded 300 bash -c "sleep 120 & exit 5"; echo rc=$?'],
                               capture_output=True, text=True, env=env, timeout=60)
            self.assertIn('rc=5', r.stdout, r.stderr); self.assertLess(time.time() - t, 30)
            self.assertIn('still running after the command ended', r.stderr)


class RunnerCleansUpOnTermTest(unittest.TestCase):
    def test_sigterm_handler_is_for_every_class(self):
        src = (ROOT / 'tools/common/run_instrumentation.py').read_text()
        self.assertRegex(src, r'(?m)^signal\.signal\(signal\.SIGTERM, _terminated\)')   # module level, not under `if args.system_settings`
        body = src[src.index('def _terminated'):src.index('CLEANUP_BUDGET =')]
        self.assertIn('sys.exit(128 + signum)', body)
        self.assertRegex(src, r'finally:\n(    .*\n)*    problems = cleanup\(\)')   # SystemExit unwinds through the cleanup

    def test_the_watchdog_waits_longer_than_the_runner_cleanup(self):
        lib = BOUNDED.read_text()
        grace = int(re.search(r'SEGNO_BOUNDED_GRACE:-(\d+)', lib).group(1))
        budget = int(re.search(r'CLEANUP_BUDGET = (\d+)', (ROOT / 'tools/common/run_instrumentation.py').read_text()).group(1))
        self.assertGreaterEqual(grace, budget + 30)
        self.assertIn('kill -0 -- -"$pid"', lib)   # the group, not the leader


if __name__ == '__main__':
    unittest.main()
