"""EM-1: emulator watchdog decision logic, the stray-package sweep selection and run_suite's preflight, with fakes only
(no real SSH, no adb, no device)."""
import os, pathlib, subprocess, sys, tempfile, unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'tools' / 'common'))
import devices, emulator_watchdog as wd, package_sweep, run_suite  # noqa: E402


class FakeEnv:
    """Scripted device states per role; `start` records SSH calls and can bring the device up."""

    def __init__(self, states, boot_after=None):
        self.states = dict(states)       # role -> (listed, boot_completed)
        self.boot_after = boot_after     # role -> seconds after start until up (None = never)
        self.t = 1_000_000.0
        self.starts, self.current, self.up_at = [], None, None
        self.held = set()                # roles whose device lock a live process holds

    def target(self, role):
        if role not in self.states:
            raise devices.DeviceError(f'{role} is not configured (set ...)')
        return devices.Target(role, f'emulator-55{60 + 2 * ["tertiary", "quaternary"].index(role)}', 'tcp:fake.invalid:5037')

    def listed(self, target):
        return self.states[target.name][0]

    def boot_completed(self, target):
        return self.states[target.name][1]

    def lock_held(self, role):
        return role in self.held

    fps = wd.Footprints({'Segno_Devhost_Tertiary': 0, 'Segno_Devhost_Quaternary': 0})   # GPU footprint (KiB) per AVD; None = read failed
    fps.ports = {'Segno_Devhost_Tertiary': {5560}, 'Segno_Devhost_Quaternary': {5562}}
    fps.rss = {'Segno_Devhost_Tertiary': 0, 'Segno_Devhost_Quaternary': 0}
    stop_rc, stop_takes = 0, True

    def footprints(self, alias):
        self.fp_reads = getattr(self, 'fp_reads', 0) + 1
        return self.fps

    def stop(self, alias, serial):
        self.stops = getattr(self, 'stops', []) + [serial]
        if self.stop_takes:
            self.up_at = None
            self.states[self.current] = (None, None)
        return self.stop_rc

    def take_role_lock(self, role):
        if role in self.held:
            return None
        self.held.add(role); self.locks = getattr(self, 'locks', []) + [('take', role)]
        return 'tok'

    def release_role_lock(self, role, token):
        self.held.discard(role); self.locks.append(('release', role))

    def oom_kills(self, alias, since):
        self.oom_since = since
        return getattr(self, 'oom', [])

    def start(self, alias, script, timeout=None):
        self.starts.append((alias, script))
        delay = (self.boot_after or {}).get(self.current)
        if delay is not None:
            self.up_at = self.t + delay
        return 0

    def now(self):
        if getattr(self, 'up_at', None) is not None and self.t >= self.up_at:
            self.states[self.current] = ('device', '1')
        return self.t

    def sleep(self, s):
        self.t += s


class WatchdogTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        p = mock.patch.dict(os.environ, {'SEGNO_WORK_ROOT': self.tmp.name, 'SEGNO_DEVHOST_SSH': 'devhost-alias',
                                          'SEGNO_LOCK_DIR': self.tmp.name,
                                          'SEGNO_PROPERTIES': os.path.join(self.tmp.name, 'none.properties')})
        p.start(); self.addCleanup(p.stop)
        self.lines = []

    def dog(self, env, **kw):
        return wd.Watchdog(env, out=self.lines.append, **kw)

    def test_classify_booting_versus_down(self):
        self.assertEqual(wd.classify('device', '1'), 'up')
        self.assertEqual(wd.classify('device', ''), 'booting')
        self.assertEqual(wd.classify('device', None), 'booting')
        self.assertEqual(wd.classify('offline', None), 'booting')
        self.assertEqual(wd.classify(None, None), 'down')
        for transient in ('unauthorized', 'authorizing', 'connecting', 'no permissions'):
            self.assertEqual(wd.classify(transient, None), 'booting', transient)   # listed = the process exists: wait
        self.assertEqual(wd.classify('error', None), 'unknown')   # adb could not run here: never a restart
        self.assertEqual(wd.classify('unreachable', None), 'unknown')   # slow / failed adb server: never a restart

    def test_slow_or_failed_adb_server_never_restarts_and_is_logged_once(self):
        env = FakeEnv({'tertiary': ('unreachable', None), 'quaternary': ('unreachable', None)})
        for _ in range(3):
            self.assertFalse(self.dog(env).run_once()); env.t += 120
        self.assertEqual(env.starts, [])
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertEqual(log.count('tertiary: state unknown'), 1)
        env.t += wd.UNKNOWN_STUCK
        self.dog(env).run_once()
        self.assertEqual(env.starts, [])
        self.assertIn('needs the owner / check the dev host', (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text())

    def test_env_listed_maps_timeout_rc_and_missing_serial(self):
        t = devices.Target('tertiary', 'emulator-5560', 'tcp:fake.invalid:5037')
        ok = lambda out, rc=0: subprocess.CompletedProcess([], rc, out, '')
        with mock.patch.object(devices.Target, 'adb', side_effect=subprocess.TimeoutExpired('adb', 10)):
            self.assertEqual(wd.Env().listed(t), 'unreachable')
        with mock.patch.object(devices.Target, 'adb', return_value=ok('', 1)):
            self.assertEqual(wd.Env().listed(t), 'unreachable')
        with mock.patch.object(devices.Target, 'adb', return_value=ok('List of devices attached\nemulator-5562\tdevice\n')):
            self.assertIsNone(wd.Env().listed(t))   # a healthy server without the serial: the only "down"
        with mock.patch.object(devices.Target, 'adb', return_value=ok('List of devices attached\nemulator-5560\tauthorizing\n')):
            self.assertEqual(wd.Env().listed(t), 'authorizing')

    def test_parse_oom_keeps_only_time_and_scope(self):
        text = ('Oct 31 01:21:03 secret-host systemd[1]: app-emulator-x.scope: A process of this unit has been killed by the OOM killer.\n'
                'Oct 31 01:22:00 secret-host kernel: oom-kill:constraint=CONSTRAINT_NONE,task=java\nOct 31 01:23:00 h x: fine\n')
        self.assertEqual(wd.parse_oom(text), [('01:21:03', 'emulator scope'), ('01:22:00', 'other')])

    def test_down_role_logs_an_oom_line_before_restarting(self):
        env = FakeEnv({'tertiary': (None, None)}); env.oom = [('01:21:03', 'emulator scope')]
        self.dog(env, wait=False).run_once()
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertIn('tertiary: oom-kill on <dev-host> at 01:21:03 (emulator scope)', log)
        self.assertLess(log.index('oom-kill'), log.index('restarting'))
        self.assertEqual(len(env.starts), 1)

    def test_role_seen_again_before_the_ssh_call_is_not_restarted(self):
        env = FakeEnv({'tertiary': (None, None)})
        def oom(alias, since):   # the emulator shows up while the journal is read (a fresh adb server listed nothing at first)
            env.states['tertiary'] = ('device', '1'); return []
        env.oom_kills = oom
        self.assertFalse(self.dog(env, wait=False).run_once())
        self.assertEqual(env.starts, [])
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertIn('not on the second look', log)
        self.assertNotIn('restarting with', log)

    def test_live_lock_holder_blocks_a_restart(self):
        env = FakeEnv({'tertiary': (None, None)}); env.held.add('tertiary')
        self.assertFalse(self.dog(env).run_once())
        self.assertEqual(env.starts, [])
        d = pathlib.Path(self.tmp.name)
        (d / 'segno-device-tertiary.lock').mkdir(); (d / 'segno-device-tertiary.lock/pid').write_text(str(os.getpid()))
        self.assertTrue(wd.Env().lock_held('tertiary'))
        (d / 'segno-device-tertiary.lock/pid').write_text('99999999')
        self.assertFalse(wd.Env().lock_held('tertiary'))   # dead holder: stale lock, free

    def test_unwritable_state_fails_safe(self):
        env = FakeEnv({'tertiary': (None, None)})
        reports = pathlib.Path(self.tmp.name) / 'reports'; reports.mkdir()
        (reports / 'emulator-watchdog.state.json').mkdir()   # cannot be written as a file
        self.assertFalse(self.dog(env).run_once()); self.assertEqual(env.starts, [])
        reports2 = pathlib.Path(self.tmp.name) / 'r2'
        with mock.patch.object(wd, 'report_dir', return_value=reports2):
            (reports2).mkdir(); (reports2 / 'emulator-watchdog.state.json').write_text('{not json')
            self.assertFalse(self.dog(env).run_once()); self.assertEqual(env.starts, [])   # corrupt state: no restart either
            self.assertEqual((reports2 / 'emulator-watchdog.state.json').read_text(), '{not json')

    def test_no_wait_kicks_without_waiting_and_counts_a_never_up_start_as_failed(self):
        env = FakeEnv({'tertiary': (None, None)})
        t0 = env.t
        self.assertFalse(self.dog(env, wait=False).run_once())
        self.assertEqual(len(env.starts), 1); self.assertEqual(env.t, t0)   # no sleep
        for _ in range(3):
            env.t += wd.MIN_GAP
            self.dog(env, wait=False).run_once()
        self.assertEqual(len(env.starts), 3)   # starts 1-3; the 4th decision sees 3 never-up starts -> gave up
        env.t += wd.MIN_GAP
        self.dog(env, wait=False).run_once()
        self.assertEqual(len(env.starts), 3)

    def test_adb_not_runnable_never_restarts(self):
        env = FakeEnv({'tertiary': ('error', None)})
        self.assertFalse(self.dog(env).run_once())
        self.assertEqual(env.starts, [])

    def test_decide_rate_limit_and_give_up(self):
        now = 10_000
        self.assertEqual(wd.decide('down', {}, now), 'restart')
        self.assertEqual(wd.decide('down', {'starts': [now - 300]}, now), 'rate-limited')
        self.assertEqual(wd.decide('down', {'starts': [now - 601]}, now), 'restart')
        self.assertEqual(wd.decide('down', {'starts': [now - 700], 'failures': [now - 3000, now - 2000, now - 700]}, now), 'gave-up')
        self.assertEqual(wd.decide('down', {'starts': [now - 700], 'failures': [now - 3700, now - 2000, now - 700]}, now), 'restart')
        self.assertEqual(wd.decide('booting', {}, now), 'wait')
        self.assertEqual(wd.decide('up', {'failures': [1, 2, 3]}, now), 'ok')

    def test_all_up_does_nothing(self):
        env = FakeEnv({'tertiary': ('device', '1'), 'quaternary': ('device', '1')})
        self.assertTrue(self.dog(env).run_once())
        self.assertEqual(env.starts, [])
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text().splitlines()
        self.assertEqual(len(log), 2); self.assertTrue(all('under threshold' in l for l in log))   # only the footprint lines

    def test_booting_role_is_never_restarted(self):
        env = FakeEnv({'tertiary': ('offline', None), 'quaternary': ('device', '0')})
        self.assertFalse(self.dog(env).run_once())
        self.assertEqual(env.starts, [])
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertIn('tertiary: booting (offline); waiting', log)
        env.t += wd.BOOT_STUCK + 60
        self.assertFalse(self.dog(env).run_once())
        self.assertEqual(env.starts, [])
        self.assertIn('needs the owner', (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text())

    def test_down_role_restarts_with_its_own_script_and_waits_for_boot(self):
        env = FakeEnv({'tertiary': (None, None), 'quaternary': ('device', '1')}, boot_after={'tertiary': 60})
        env.current = 'tertiary'
        self.assertTrue(self.dog(env).run_once())
        self.assertEqual(env.starts, [('devhost-alias', '~/start-devhost-emulator.sh Segno_Devhost_Tertiary')])
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertIn('tertiary: down (not listed); restarting with ~/start-devhost-emulator.sh Segno_Devhost_Tertiary on <dev-host>', log)
        self.assertRegex(log, r'tertiary: restarted: up after (60|65) s')
        self.assertNotIn('devhost-alias', log); self.assertNotIn('fake.invalid', log)

    def test_one_restart_per_ten_minutes_then_give_up_after_three_failures_in_an_hour(self):
        env = FakeEnv({'quaternary': (None, None)})
        env.current = 'quaternary'
        self.assertFalse(self.dog(env).run_once())
        self.assertEqual([s for _, s in env.starts], ['~/start-devhost-emulator.sh Segno_Devhost_Quaternary'])
        env.t += 60   # next pass 1 min later (after the 4 min wait): rate-limited, no second start
        self.assertFalse(self.dog(env).run_once()); self.assertEqual(len(env.starts), 1)
        for _ in range(2):
            env.t += wd.MIN_GAP
            self.assertFalse(self.dog(env).run_once())
        self.assertEqual(len(env.starts), 3)
        env.t += wd.MIN_GAP
        self.assertFalse(self.dog(env).run_once())
        self.assertEqual(len(env.starts), 3)   # gave up
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertEqual(log.count('needs the owner'), 1)
        env.t += wd.FAIL_WINDOW   # sticky: the failures aged out but nobody reset it
        self.dog(env).run_once(); self.assertEqual(len(env.starts), 3)
        self.assertEqual(log.count('giving up'), 1)
        marker = pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.quaternary.needs-owner'
        self.assertTrue(marker.exists())
        marker.unlink()   # removed by hand: the manual reset
        self.dog(env).run_once(); self.assertEqual(len(env.starts), 4)

    def test_dry_run_never_calls_ssh_or_writes(self):
        env = FakeEnv({'tertiary': (None, None)})
        self.assertFalse(self.dog(env, dry_run=True).run_once())
        self.assertEqual(env.starts, [])
        self.assertTrue(any('would run ~/start-devhost-emulator.sh Segno_Devhost_Tertiary' in l for l in self.lines))
        self.assertFalse((pathlib.Path(self.tmp.name) / 'reports').exists())

    def test_missing_or_unsafe_alias_never_runs_ssh(self):
        env = FakeEnv({'tertiary': (None, None)})
        with mock.patch.dict(os.environ, {'SEGNO_DEVHOST_SSH': '', 'SEGNO_PROPERTIES': str(pathlib.Path(self.tmp.name) / 'none')}):
            self.assertFalse(self.dog(env).run_once())
        with mock.patch.dict(os.environ, {'SEGNO_DEVHOST_SSH': '-oProxyCommand=x'}):
            self.assertFalse(self.dog(env).run_once())
        self.assertEqual(env.starts, [])
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertIn('no SSH alias configured', log); self.assertIn('not a plain ssh alias', log)
        self.assertNotIn('ProxyCommand', log)

    def test_a_refused_devhost_setting_is_logged_and_never_runs_ssh(self):
        env = FakeEnv({'tertiary': (None, None), 'quaternary': (None, None)})
        props = pathlib.Path(self.tmp.name) / 'bad.properties'
        props.write_text('segno.devhost.startScript=~/bin/start.sh\n')
        with mock.patch.dict(os.environ, {'SEGNO_DEVHOST_SSH': 'devhost', 'SEGNO_PROPERTIES': str(props)}):
            self.assertFalse(self.dog(env).run_once())
        self.assertEqual(env.starts, [])
        log = (pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log').read_text()
        self.assertEqual(log.count('cannot restart: segno.devhost.startScript'), 2, log)   # both roles, no exception

    def test_local_and_unconfigured_roles_are_not_watched(self):
        env = FakeEnv({'tertiary': (None, None)})
        local = devices.Target('tertiary', 'emulator-5560', None)
        with mock.patch.object(env, 'target', side_effect=lambda r: local if r == 'tertiary' else env.__class__.target(env, r)):
            self.assertTrue(self.dog(env).run_once())   # quaternary unconfigured, tertiary on the local adb server
        self.assertEqual(env.starts, [])
        with self.assertRaises(ValueError):
            self.dog(env).watched(['primary'])

    def test_lock_excludes_a_second_watchdog_and_kick_skips(self):
        held = wd.Lock(); self.assertTrue(held.acquire(0)); self.addCleanup(held.release)
        iso = dict(os.environ, SEGNO_PROPERTIES=str(pathlib.Path(self.tmp.name) / 'none'), PATH=self.tmp.name)   # no adb, no ssh
        r = subprocess.run([sys.executable, '-I', str(ROOT / 'tools/common/emulator_watchdog.py'), '--kick', 'tertiary'],
                           env=iso, capture_output=True, text=True, timeout=30)
        self.assertEqual(r.returncode, 0); self.assertEqual(r.stdout + r.stderr, '')
        self.assertFalse(wd.Lock().acquire(0))

    def test_kick_without_alias_is_silent_and_never_fails(self):
        env = dict(os.environ, SEGNO_DEVHOST_SSH='', SEGNO_PROPERTIES=str(pathlib.Path(self.tmp.name) / 'none'))
        for role in ('tertiary', 'primary', 'secondary'):
            r = subprocess.run([sys.executable, '-I', str(ROOT / 'tools/common/emulator_watchdog.py'), '--kick', role],
                               env=env, capture_output=True, text=True, timeout=30)
            self.assertEqual((r.returncode, r.stdout, r.stderr), (0, '', ''), role)
        self.assertFalse((pathlib.Path(self.tmp.name) / 'reports').exists())


class WithLockKickTest(unittest.TestCase):
    def test_kick_is_detached_and_cannot_fail_a_claim(self):
        text = (ROOT / 'scripts/with-lock.sh').read_text()
        body = text[text.index('kick_watchdog() {'):text.index('role_of() {')]
        self.assertIn('nohup', body); self.assertIn('</dev/null >/dev/null 2>&1 &', body); self.assertIn('return 0', body)
        self.assertIn('kick_watchdog "$kick_rc"', text)   # a down role found by any-test/any-of/settings-test, after the lock is released
        self.assertNotIn('kick_watchdog "${name#device:}"', text)   # a named claim never kicks (it is about to hold the lock)
        self.assertIn('[[ $kicked == *" $1 "* ]] && return 0', body)   # once per role per run


class SweepSelectionTest(unittest.TestCase):
    def test_protected_demo_and_foreign_packages_are_never_picked(self):
        installed = ['io.github.segno_app.android', 'io.github.segno_app.android.test',
                     'io.github.segno_app.android.demofix', 'io.github.segno_app.android.nightly', 'io.github.segno_app.android.nightly.test',
                     'io.github.segno_app.android.st1.test', 'io.github.segno_app.benchmark', 'io.github.segno_app.android.Bad']
        self.assertEqual(package_sweep.strays(installed),
                         ['io.github.segno_app.android.nightly.test', 'io.github.segno_app.android.st1.test', 'io.github.segno_app.android.demofix',
                          'io.github.segno_app.android.nightly'])

    def test_sweep_all_removes_test_first_never_protected_and_never_primary(self):
        calls = []
        class Dev:
            name = 'tertiary'
            def adb(self, *a, **k):
                calls.append(a); return subprocess.CompletedProcess([], 0, 'device\n' if a[0] == 'get-state' else '', '')
            def redact(self, s): return s
        installed = [['io.github.segno_app.android', 'io.github.segno_app.android.x', 'io.github.segno_app.android.x.test'], []]
        with mock.patch.object(package_sweep.apk_guard, 'device', return_value=Dev()), \
             mock.patch.object(package_sweep.apk_guard, 'installed_segno_packages', side_effect=lambda r: installed.pop(0)), \
             mock.patch.object(package_sweep.apk_guard, 'require_isolated') as req:
            self.assertEqual(package_sweep.sweep_all('tertiary'), 0)
        self.assertEqual([c[1] for c in calls if c[0] == 'uninstall'], ['io.github.segno_app.android.x.test', 'io.github.segno_app.android.x'])
        self.assertEqual([c.args[0] for c in req.call_args_list], ['io.github.segno_app.android.x.test', 'io.github.segno_app.android.x'])
        calls.clear()
        self.assertEqual(package_sweep.sweep_all('primary'), 0); self.assertEqual(calls, [])

    def test_all_stray_needs_a_locked_role(self):
        env = {k: v for k, v in os.environ.items() if k != 'SEGNO_DEVICE_TARGET'}
        r = subprocess.run([sys.executable, '-I', str(ROOT / 'tools/common/package_sweep.py'), '--all-stray'],
                           env=env, capture_output=True, text=True, timeout=30)
        self.assertNotEqual(r.returncode, 0); self.assertIn('SEGNO_DEVICE_TARGET', r.stderr)


class PreflightTest(unittest.TestCase):
    def test_held_roles_are_skipped_and_named_and_removals_reported(self):
        results = {'primary': ('clean', 'nothing stray on primary'),
                   'secondary': ('held', 'secondary: lock held by another run (a live test); not swept'),
                   'tertiary': ('removed', 'removed io.github.segno_app.android.x.test, io.github.segno_app.android.x on tertiary')}
        resolvable = lambda role: role if role in results else (_ for _ in ()).throw(devices.DeviceError('not configured'))
        swept = []
        with mock.patch.object(devices, 'resolve', side_effect=resolvable):
            lines = run_suite.preflight(watchdog=lambda: (0, ['tertiary: up (emulator-5560)']),
                                        sweep=lambda r: (swept.append(r), results[r])[1], emit=lambda l: None)
        self.assertEqual(swept, ['secondary', 'tertiary'])   # primary is the owner's device: never swept
        self.assertTrue(any(l.startswith('PREFLIGHT cleanup skipped: primary') for l in lines))
        self.assertIn('PREFLIGHT cleanup held: secondary: lock held by another run (a live test); not swept', lines)
        self.assertIn('PREFLIGHT cleanup removed: removed io.github.segno_app.android.x.test, io.github.segno_app.android.x on tertiary', lines)
        self.assertIn('PREFLIGHT watchdog: all dev-host emulators up', lines)

    def test_sweep_maps_lock_busy_to_held(self):
        proc = mock.Mock(args=[], returncode=75); proc.communicate.return_value = ('', 'with-lock: device:secondary is busy\n')
        with mock.patch.object(run_suite.subprocess, 'Popen', return_value=proc) as popen:
            self.assertEqual(run_suite.sweep_role_locked('secondary')[0], 'held')
        self.assertIn('SEGNO_LOCK_NOWAIT=1', popen.call_args[0][0][2]); self.assertIn('--all-stray', popen.call_args[0][0][2])
        self.assertTrue(popen.call_args[1]['start_new_session'])
        with mock.patch.object(run_suite.subprocess, 'Popen', side_effect=OSError('x')):
            self.assertEqual(run_suite.sweep_role_locked('secondary')[0], 'error')   # never stops the suite

    def test_preflight_watchdog_is_no_wait_with_a_short_budget(self):
        fake = subprocess.CompletedProcess([], 0, 'tertiary: up\n', '')
        with mock.patch.object(run_suite.subprocess, 'run', return_value=fake) as run:
            run_suite.run_watchdog()
        self.assertIn('--no-wait', run.call_args[0][0]); self.assertLessEqual(run.call_args[1]['timeout'], 180)
        with mock.patch.object(run_suite.subprocess, 'run', side_effect=subprocess.TimeoutExpired('x', 1)):
            self.assertEqual(run_suite.run_watchdog()[0], 3)

    def test_watchdog_failure_never_stops_the_suite(self):
        with mock.patch.object(run_suite.subprocess, 'run', side_effect=OSError('x')):
            rc, lines = run_suite.run_watchdog()
        self.assertEqual(rc, 3)
        out = run_suite.preflight(watchdog=lambda: (1, []), sweep=lambda r: ('clean', r), emit=lambda l: None)
        self.assertTrue(any('not all up' in l for l in out))




GB = 1024 * 1024   # KiB


class GpuFootprintTest(unittest.TestCase):
    """EM-1b: GPU-leak restarts of idle dev-host emulators, with fakes only (no SSH, no emu kill)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        p = mock.patch.dict(os.environ, {'SEGNO_WORK_ROOT': self.tmp.name, 'SEGNO_DEVHOST_SSH': 'devhost-alias',
                                          'SEGNO_LOCK_DIR': self.tmp.name,
                                          'SEGNO_PROPERTIES': os.path.join(self.tmp.name, 'none.properties')})
        p.start(); self.addCleanup(p.stop)
        os.environ.pop(wd.MEM_LIMIT_ENV, None)
        self.lines = []

    def env(self, tert_kib, quat_kib=0, **kw):
        env = FakeEnv({'tertiary': ('device', '1'), 'quaternary': ('device', '1')}, **kw)
        env.fps = self.fp({'Segno_Devhost_Tertiary': tert_kib, 'Segno_Devhost_Quaternary': quat_kib})
        env.current = 'tertiary'; env.locks = []
        return env

    @staticmethod
    def fp(kibs, ports=None, rss=None):
        f = wd.Footprints(kibs)
        f.rss = rss if rss is not None else {a: 0 for a in kibs}
        f.ports = ports if ports is not None else {'Segno_Devhost_Tertiary': {5560}, 'Segno_Devhost_Quaternary': {5562}}
        return f

    def run_pass(self, env, **kw):
        return wd.Watchdog(env, out=self.lines.append, **kw).run_once()

    def log(self):
        f = pathlib.Path(self.tmp.name) / 'reports/emulator-watchdog.log'
        return f.read_text() if f.exists() else ''

    def test_parse_footprints(self):
        r = wd.parse_footprints('FP Segno_Devhost_Tertiary 5560 5662310 3900000\nFP Segno_Devhost_Quaternary 5562 0 4700000\nEND\n')
        self.assertEqual(r, {'Segno_Devhost_Tertiary': 5662310, 'Segno_Devhost_Quaternary': 0})
        self.assertEqual(r.ports, {'Segno_Devhost_Tertiary': {5560}, 'Segno_Devhost_Quaternary': {5562}})
        self.assertEqual(r.rss, {'Segno_Devhost_Tertiary': 3900000, 'Segno_Devhost_Quaternary': 4700000})
        r = wd.parse_footprints('FP Segno_Devhost_Tertiary - ? ?\nEND\n')   # unreadable fdinfo / no port
        self.assertEqual(r, {'Segno_Devhost_Tertiary': None}); self.assertEqual(r.rss, {'Segno_Devhost_Tertiary': None}); self.assertEqual(r.ports, {'Segno_Devhost_Tertiary': set()})
        self.assertEqual(wd.parse_footprints('END\n'), {})                     # no emulator running
        r = wd.parse_footprints('FP A 5560 123 ?\nEND\n')      # only RSS unknown
        self.assertEqual(r, {'A': 123}); self.assertEqual(r.rss, {'A': None})
        r = wd.parse_footprints('FP A 5560 ? 123\nEND\n')      # only GPU unknown
        self.assertEqual(r, {'A': None}); self.assertEqual(r.rss, {'A': 123})
        r = wd.parse_footprints('FP A 5560 10 100\nFP A - 20 200\nEND\n')   # two processes: sums
        self.assertEqual(r, {'A': 30}); self.assertEqual(r.rss, {'A': 300})
        r = wd.parse_footprints('FP A 5560 10 100\nFP A - 20 ?\nEND\n')    # one unknown makes the sum unknown, never partial
        self.assertEqual(r, {'A': 30}); self.assertEqual(r.rss, {'A': None})
        self.assertIsNone(wd.parse_footprints('FP A 5560 1 12a\nEND\n'))     # garbled RSS: unknown
        self.assertIsNone(wd.parse_footprints('FP Segno_Devhost_Quaternary 5562 0 1\n'))           # cut off (timeout): unknown
        self.assertIsNone(wd.parse_footprints('FP Segno_Devhost_Quaternary 5562 x 1\nEND\n'))      # malformed: unknown
        self.assertIsNone(wd.parse_footprints('Permission denied\nEND\n'))

    def test_under_threshold_never_restarts_and_logs_at_most_every_30_min(self):
        env = self.env(8 * GB, 0)   # swiftshader role: 0 = under threshold, not an error
        self.assertTrue(self.run_pass(env))
        self.assertEqual(getattr(env, 'stops', []), []); self.assertEqual(env.starts, [])
        self.assertEqual(env.fp_reads, 1)   # one read per pass for all roles
        self.assertIn('tertiary: memory 8.0 GB (process 0.0 + GPU 8.0), under threshold (9.0 GB)', self.log())
        self.assertIn('quaternary: memory 0.0 GB (process 0.0 + GPU 0.0), under threshold (9.0 GB)', self.log())
        env.t += 600; self.run_pass(env)
        self.assertEqual(self.log().count('under threshold'), 2)   # not re-logged within 30 min
        self.assertTrue(any(l.startswith('tertiary: memory 8.0 GB') for l in self.lines[-4:]))   # still printed (--once)
        env.t += wd.GPU_LOG_EVERY; self.run_pass(env)
        self.assertEqual(self.log().count('under threshold'), 4)

    def test_over_threshold_and_idle_stops_restarts_and_releases_the_lock(self):
        env = self.env(10 * GB, boot_after={'tertiary': 60})
        self.assertTrue(self.run_pass(env))
        self.assertEqual(env.stops, ['emulator-5560'])
        self.assertEqual(env.starts, [('devhost-alias', '~/start-devhost-emulator.sh Segno_Devhost_Tertiary')])
        self.assertEqual(env.locks, [('take', 'tertiary'), ('release', 'tertiary')])
        log = self.log()
        self.assertIn('tertiary: memory 10.0 GB (process 0.0 + GPU 10.0), over 9.0 GB and idle; stopping and restarting it', log)
        self.assertIn('tertiary: restarted after the memory threshold: up after', log)
        self.assertNotIn('emulator-5560', log)   # no serials, hosts or pids in the log
        self.assertNotIn('devhost-alias', log)
        env.t += 120; self.run_pass(env)        # still over (fake): one restart per 10 min
        self.assertEqual(len(env.stops), 1)
        self.assertIn('at most one per 10 min', self.log())

    def test_a_refused_setting_never_stops_an_emulator_that_is_over(self):
        props = pathlib.Path(self.tmp.name) / 'bad.properties'
        props.write_text('segno.devhost.startScript=~/bin/start.sh\n')
        env = self.env(10 * GB, boot_after={'tertiary': 60})
        with mock.patch.dict(os.environ, {'SEGNO_PROPERTIES': str(props)}):
            self.run_pass(env)
        self.assertEqual(getattr(env, 'stops', []), []); self.assertEqual(env.starts, [])
        self.assertIn('tertiary: memory not checked; cannot restart: segno.devhost.startScript', self.log())

    def test_busy_role_waits_for_idle_then_restarts(self):
        env = self.env(10 * GB, boot_after={'tertiary': 30}); env.held.add('tertiary')
        self.run_pass(env)
        self.assertEqual(getattr(env, 'stops', []), [])
        self.assertIn('tertiary: memory 10.0 GB (process 0.0 + GPU 10.0), over 9.0 GB, waiting for idle', self.log())
        env.t += 120; self.run_pass(env)
        self.assertEqual(self.log().count('waiting for idle'), 1)   # an unchanged event is not re-logged every pass
        env.held.discard('tertiary'); env.t += 120
        self.run_pass(env)
        self.assertEqual(env.stops, ['emulator-5560'])
        self.assertNotIn('tertiary', env.held)   # released after boot

    def test_stop_failure_is_rate_limited_like_any_restart_counts_and_gives_up_after_three(self):
        env = self.env(10 * GB); env.stop_takes = False; env.stop_rc = 1
        for _ in range(4):                       # passes 120 s apart: ONE stop attempt, then the 10 min rate limit
            self.assertTrue(self.run_pass(env))   # still up
            env.t += 120
        self.assertEqual(len(env.stops), 1); self.assertEqual(env.starts, [])
        self.assertIn('at most one per 10 min', self.log())
        for _ in range(2):
            env.t += wd.MIN_GAP; self.run_pass(env)
        self.assertEqual(len(env.stops), 3)
        env.t += wd.MIN_GAP; self.run_pass(env)
        self.assertEqual(len(env.stops), 3)
        self.assertNotIn('tertiary', env.held)
        log = self.log()
        self.assertIn('stop did not take effect (rc=1', log)
        self.assertIn('memory-restart failure 3/3 this hour', log)
        self.assertIn('3 failed memory restarts in the last hour', log); self.assertIn('needs the owner', log)
        env.t += wd.FAIL_WINDOW; self.run_pass(env)
        self.assertEqual(len(env.stops), 4)   # the failures aged out: tried again

    def test_boot_failure_after_stop_is_a_failure_and_releases_the_lock(self):
        env = self.env(10 * GB)   # never boots again
        self.assertFalse(self.run_pass(env))
        self.assertEqual(len(env.stops), 1); self.assertEqual(len(env.starts), 1)
        self.assertNotIn('tertiary', env.held)
        self.assertIn('memory restart failed: not up after 240 s', self.log())

    def test_unknown_read_never_restarts(self):
        for fps in (None, self.fp({'Segno_Devhost_Quaternary': 0})):   # SSH/parse failure; no process for the role's AVD
            env = self.env(0); env.fps = fps
            self.assertTrue(self.run_pass(env))
            self.assertEqual(getattr(env, 'stops', []), []); self.assertEqual(env.locks, [])
        self.assertIn('tertiary: memory footprint unknown (read failed); not restarting', self.log())
        self.assertIn('tertiary: memory footprint unknown (no emulator process for its AVD); not restarting', self.lines[-4])

    def test_unreadable_fdinfo_is_unknown_not_zero_but_swiftshader_zero_is_under(self):
        env = self.env(0); env.fps = self.fp({'Segno_Devhost_Tertiary': None, 'Segno_Devhost_Quaternary': 0})   # tertiary unreadable, quaternary swiftshader
        self.assertTrue(self.run_pass(env))
        self.assertEqual(getattr(env, 'stops', []), []); self.assertEqual(env.locks, [])
        log = self.log()
        self.assertIn('tertiary: memory footprint unknown (fdinfo not readable); not restarting', log)
        self.assertNotIn('tertiary: memory ', log.replace('memory footprint unknown', ''))
        self.assertIn('quaternary: memory 0.0 GB (process 0.0 + GPU 0.0), under threshold', log)

    def test_avd_process_with_another_console_port_is_unknown_and_never_stopped(self):
        env = self.env(10 * GB)
        env.fps = self.fp({'Segno_Devhost_Tertiary': 10 * GB, 'Segno_Devhost_Quaternary': 0}, ports={'Segno_Devhost_Tertiary': {5562}, 'Segno_Devhost_Quaternary': {5562}})
        self.assertTrue(self.run_pass(env))
        self.assertEqual(getattr(env, 'stops', []), []); self.assertEqual(env.locks, []); self.assertEqual(env.starts, [])
        self.assertIn("tertiary: memory footprint unknown (the AVD process does not have this role's console port)", self.log())
        env.fps = self.fp({'Segno_Devhost_Tertiary': 10 * GB, 'Segno_Devhost_Quaternary': 0}, ports={'Segno_Devhost_Quaternary': {5562}, 'Segno_Devhost_Tertiary': set()})
        env.t += 4000; self.run_pass(env)   # no -port in the cmdline either
        self.assertEqual(getattr(env, 'stops', []), [])

    def test_rss_only_growth_swiftshader_restarts_gpu_only_and_mixed_use_the_sum(self):
        env = self.env(0); env.fps = self.fp({'Segno_Devhost_Tertiary': 0, 'Segno_Devhost_Quaternary': 0}, rss={'Segno_Devhost_Tertiary': 8 * GB, 'Segno_Devhost_Quaternary': 0})
        self.run_pass(env)   # RSS 8 + GPU 0: under
        self.assertEqual(getattr(env, 'stops', []), [])
        self.assertIn('tertiary: memory 8.0 GB (process 8.0 + GPU 0.0), under threshold', self.log())
        env = self.env(0, boot_after={'quaternary': 30}); env.current = 'quaternary'
        env.fps = self.fp({'Segno_Devhost_Tertiary': 0, 'Segno_Devhost_Quaternary': 0}, rss={'Segno_Devhost_Tertiary': 0, 'Segno_Devhost_Quaternary': 10 * GB})
        self.run_pass(env)   # software rendering, RSS alone over the limit
        self.assertEqual(env.stops, ['emulator-5562'])
        self.assertIn('quaternary: memory 10.0 GB (process 10.0 + GPU 0.0), over 9.0 GB and idle', self.log())
        env = self.env(0); env.t += 9000   # mixed: each part under 9, sum over
        env.fps = self.fp({'Segno_Devhost_Tertiary': 5 * GB, 'Segno_Devhost_Quaternary': 0}, rss={'Segno_Devhost_Tertiary': 4 * GB + GB // 2, 'Segno_Devhost_Quaternary': 0})
        env.current = 'tertiary'; env.boot_after = {'tertiary': 30}
        self.run_pass(env)
        self.assertEqual(env.stops, ['emulator-5560'])
        self.assertIn('tertiary: memory 9.5 GB (process 4.5 + GPU 5.0), over 9.0 GB and idle', self.log())

    def test_still_over_after_a_successful_restart_counts_as_failure_and_gives_up(self):
        env = self.env(10 * GB, boot_after={'tertiary': 30})   # every boot comes up, footprint stays over
        self.assertTrue(self.run_pass(env))
        self.assertEqual(len(env.stops), 1)
        self.assertNotIn('still over', self.log())
        for n in (2, 3):
            env.t += wd.MIN_GAP; self.run_pass(env)
            self.assertEqual(len(env.stops), n)
            self.assertIn(f'still over after the restart', self.log())
            self.assertIn(f'counted as a failed restart ({n - 1}/3 this hour)', self.log())
        env.t += wd.MIN_GAP; self.run_pass(env)
        self.assertEqual(len(env.stops), 3)   # third failure: give up, no endless restarts
        self.assertIn('(3/3 this hour)', self.log()); self.assertIn('needs the owner', self.log())
        env.t += wd.MIN_GAP; self.run_pass(env)
        self.assertEqual(len(env.stops), 3)

    def test_under_after_a_successful_restart_is_no_failure(self):
        env = self.env(10 * GB, boot_after={'tertiary': 30})
        self.run_pass(env)
        env.fps = self.fp({'Segno_Devhost_Tertiary': 2 * GB, 'Segno_Devhost_Quaternary': 0})
        env.t += wd.MIN_GAP; self.run_pass(env)
        env.fps = self.fp({'Segno_Devhost_Tertiary': 10 * GB, 'Segno_Devhost_Quaternary': 0})   # grows later, long after the restart
        env.t += wd.RESTART_RECHECK; self.run_pass(env)
        self.assertNotIn('still over', self.log())

    def test_unreadable_rss_is_unknown_and_never_restarts(self):
        env = self.env(0)
        env.fps = self.fp({'Segno_Devhost_Tertiary': 10 * GB, 'Segno_Devhost_Quaternary': 0}, rss={'Segno_Devhost_Tertiary': None, 'Segno_Devhost_Quaternary': 0})
        self.assertTrue(self.run_pass(env))
        self.assertEqual(getattr(env, 'stops', []), []); self.assertEqual(env.locks, [])
        self.assertIn('tertiary: memory footprint unknown (process memory not readable); not restarting', self.log())

    def test_stale_role_lock_is_recovered_and_a_live_one_is_not(self):
        real = wd.Env(); d = pathlib.Path(self.tmp.name) / 'segno-device-tertiary.lock'
        d.mkdir(); (d / 'pid').write_text('99999999\n')   # dead holder
        token = real.take_role_lock('tertiary')
        self.assertTrue(token); self.assertTrue(real.stale_recovered)
        self.assertEqual((d / 'pid').read_text().strip(), str(os.getpid()))
        self.assertEqual([x.name for x in pathlib.Path(self.tmp.name).iterdir() if 'recover' in x.name or 'stale' in x.name], [])
        real.release_role_lock('tertiary', token); self.assertFalse(d.exists())
        d.mkdir(); (d / 'pid').write_text(f'{os.getppid()}\n')   # a live process (or EPERM): never taken
        self.assertIsNone(real.take_role_lock('tertiary')); self.assertFalse(real.stale_recovered)
        self.assertEqual((d / 'pid').read_text().strip(), str(os.getppid()))
        shutil = __import__('shutil'); shutil.rmtree(d)
        d.mkdir()   # no pid file, young: a holder still starting
        self.assertIsNone(real.take_role_lock('tertiary'))

    def test_stale_lock_recovery_is_logged_distinctly_from_waiting(self):
        env = self.env(10 * GB, boot_after={'tertiary': 30}); env.stale_recovered = True
        self.run_pass(env)
        self.assertIn('stale lock recovered', self.log()); self.assertNotIn('waiting for idle', self.log())
        self.assertEqual(len(env.stops), 1)

    def test_sigterm_and_sighup_exit_through_the_cleanup(self):
        import signal
        old = wd.install_signal_handlers()
        try:
            for sig in (signal.SIGTERM, signal.SIGHUP):
                real = wd.Env(); released = []
                token = real.take_role_lock('tertiary')
                with self.assertRaises(SystemExit) as cm:
                    try:
                        os.kill(os.getpid(), sig); time_sleep = __import__('time').sleep(1)
                    finally:
                        real.release_role_lock('tertiary', token); released.append(1)
                self.assertEqual(cm.exception.code, 128 + sig); self.assertEqual(released, [1])
                self.assertFalse((pathlib.Path(self.tmp.name) / 'segno-device-tertiary.lock').exists())
        finally:
            for sig, h in old.items():
                signal.signal(sig, h)

    def test_threshold_env_override_and_dry_run(self):
        os.environ[wd.MEM_LIMIT_ENV] = '100'
        env = self.env(200 * 1024)
        wd.Watchdog(env, dry_run=True, out=self.lines.append).run_once()
        self.assertEqual(getattr(env, 'stops', []), []); self.assertEqual(env.locks, [])
        self.assertTrue(any('over 0.1 GB and idle; would stop it' in l for l in self.lines))
        self.assertEqual(self.log(), '')
        self.run_pass(env)
        self.assertEqual(env.stops, ['emulator-5560'])

    def test_no_wait_and_kick_never_read_footprints(self):
        env = self.env(10 * GB)
        wd.Watchdog(env, out=self.lines.append, wait=False).run_once()
        wd.Watchdog(env, out=self.lines.append, gpu=False).run_once()
        self.assertEqual(getattr(env, 'fp_reads', 0), 0); self.assertEqual(getattr(env, 'stops', []), [])

    def test_real_role_lock_is_never_stolen_and_only_the_owner_releases(self):
        real = wd.Env(); d = pathlib.Path(self.tmp.name) / 'segno-device-tertiary.lock'
        d.mkdir(); (d / 'pid').write_text(f'{os.getppid()}\n')   # a live holder is never taken
        self.assertIsNone(real.take_role_lock('tertiary'))
        self.assertEqual((d / 'pid').read_text(), f'{os.getppid()}\n')
        (d / 'pid').unlink(); d.rmdir()
        token = real.take_role_lock('tertiary')
        self.assertTrue(token); self.assertEqual((d / 'pid').read_text().strip(), str(os.getpid()))
        self.assertTrue(real.lock_held('tertiary'))   # the EM-1 down path and with-lock see a live holder
        real.release_role_lock('tertiary', 'other-token'); self.assertTrue(d.exists())
        real.release_role_lock('tertiary', token); self.assertFalse(d.exists())

    def test_old_state_fields_survive(self):
        env = self.env(0)
        reports = pathlib.Path(self.tmp.name) / 'reports'; reports.mkdir()
        old = {'tertiary': {'failures': [], 'last_ok': 1.0, 'starts': [], 'logged': 'up'}}
        (reports / 'emulator-watchdog.state.json').write_text(__import__('json').dumps(old))
        self.run_pass(env)
        new = __import__('json').loads((reports / 'emulator-watchdog.state.json').read_text())
        self.assertTrue({'failures', 'last_ok', 'starts', 'logged'} <= set(new['tertiary']))
        self.assertEqual(new['tertiary']['logged'], 'up'); self.assertEqual(new['tertiary']['gpu_event'], 'under')


class DevhostSettingsTest(unittest.TestCase):
    """The start script and AVD names come from ~/.segno-dev.properties, else neutral defaults; odd values are refused."""
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.props = os.path.join(self.tmp.name, 'dev.properties')
        p = mock.patch.dict(os.environ, {'SEGNO_PROPERTIES': self.props}); p.start(); self.addCleanup(p.stop)

    def test_defaults_without_the_keys(self):
        self.assertEqual(wd.start_command('tertiary'), '~/start-devhost-emulator.sh Segno_Devhost_Tertiary')
        self.assertEqual(wd.avd_name('quaternary'), 'Segno_Devhost_Quaternary')

    def test_configured_names(self):
        pathlib.Path(self.props).write_text('segno.devhost.startScript=~/start-x.sh\nsegno.devhost.avd.tertiary=My_Tertiary\n')
        self.assertEqual(wd.start_command('tertiary'), '~/start-x.sh My_Tertiary')
        self.assertEqual(wd.avd_name('quaternary'), 'Segno_Devhost_Quaternary')

    def test_unsafe_values_are_refused(self):
        for line in ('segno.devhost.startScript=~/x.sh; rm -rf ~', 'segno.devhost.startScript=/usr/bin/x.sh',
                     'segno.devhost.avd.tertiary=a b', 'segno.devhost.avd.tertiary=$(id)'):
            pathlib.Path(self.props).write_text(line + '\n')
            with self.subTest(line=line), self.assertRaises(ValueError):
                wd.start_command('tertiary')


if __name__ == '__main__':
    unittest.main()
