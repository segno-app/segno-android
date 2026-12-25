"""Tests for device targets: tools/common/devices.py, scripts/lib/devices.sh, per-target locks in scripts/with-lock.sh,
and the target/system-settings/leftover checks in apk_guard.py. Fake adb on PATH; fake (non-routable) server address.
Run: python3 -m unittest discover -s tools/common/tests"""
import os, pathlib, re, stat, subprocess, sys, tempfile, time, unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'tools' / 'common'))
import apk_guard  # noqa: E402
import devices  # noqa: E402

REMOTE = 'tcp:203.0.113.7:5037'  # TEST-NET-3, never routable
OWN_SERVER = 'tcp:198.51.100.2:5037'


class Env(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.dir = pathlib.Path(self.tmp.name)
        self.props = self.dir / 'props'
        self.props.write_text(f'# comment\nsegno.qa.password=secret\nsegno.emu.secondary={REMOTE}/emulator-5560\n')
        self.log = self.dir / 'adb.log'
        adb = self.dir / 'bin' / 'adb'; adb.parent.mkdir()
        adb.write_text(f'#!/bin/sh\necho "SERVER=${{ADB_SERVER_SOCKET:-default}} SERIAL=${{ANDROID_SERIAL:-none}} ARGS=$*" >> "{self.log}"\n'
                       f'case ",${{FAKE_DOWN:-}}," in *",$ANDROID_SERIAL,"*) case "$*" in *get-state*) echo "error: device offline" >&2; exit 1;; esac;; esac\n'
                       f'case "$*" in *get-state*) echo device;; *"pm list packages"*) printf "$FAKE_PACKAGES";; esac\nexit 0\n')
        adb.chmod(adb.stat().st_mode | stat.S_IEXEC)
        patch = mock.patch.dict(os.environ, {'SEGNO_PROPERTIES': str(self.props), 'PATH': f'{adb.parent}:{os.environ["PATH"]}',
                                             'ADB_SERVER_SOCKET': OWN_SERVER})
        patch.start(); self.addCleanup(patch.stop)
        os.environ.pop('SEGNO_DEVICE_TARGET', None)
        devices._VERIFIED_APKS.clear()   # the verified-APK registry is process-global: no test sees another's entries

    def calls(self):
        return self.log.read_text().splitlines() if self.log.exists() else []


TERTIARY = 'tcp:198.51.100.40:5037'


class Resolve(Env):
    def write(self, **lines):
        self.props.write_text(''.join(f'{k.replace("_", ".")}={v}\n' for k, v in lines.items()))

    def test_primary_defaults_to_the_inherited_server_and_5556(self):
        t = devices.resolve()
        self.assertEqual((t.name, t.serial, t.server), ('primary', 'emulator-5556', OWN_SERVER))

    def test_primary_spec_forms(self):
        for spec, serial in (('emulator-5554', 'emulator-5554'), ('local/emulator-5554', 'emulator-5554')):
            self.write(segno_emu_primary=spec)
            t = devices.resolve('primary')
            self.assertEqual((t.serial, t.server), (serial, OWN_SERVER), spec)   # `local` = the default adb server, resolved once
        with mock.patch.dict(os.environ, {'SEGNO_EMU_PRIMARY': 'tcp:198.51.100.5:5037/emulator-5600'}):
            t = devices.resolve('primary')
            self.assertEqual((t.serial, t.server), ('emulator-5600', 'tcp:198.51.100.5:5037'))

    def test_secondary_uses_its_server_and_serial(self):
        t = devices.resolve('secondary')
        self.assertEqual((t.name, t.serial, t.server), ('secondary', 'emulator-5560', REMOTE))
        self.assertEqual(t.env({})['ADB_SERVER_SOCKET'], REMOTE)
        self.assertEqual(t.adb_cmd('devices'), ['adb', '-s', 'emulator-5560', 'devices'])
        with mock.patch.dict(os.environ, {'SEGNO_EMU_SECONDARY': f'{TERTIARY}/emulator-5562', 'SEGNO_DEVICE_TARGET': 'secondary'}):
            self.assertEqual((devices.resolve().serial, devices.resolve().server), ('emulator-5562', TERTIARY))   # env beats the file

    def test_tertiary_is_unconfigured_until_the_key_exists(self):
        with self.assertRaises(devices.DeviceError) as e:
            devices.resolve('tertiary')
        self.assertIn('segno.emu.tertiary', str(e.exception))
        self.assertIn('SEGNO_EMU_TERTIARY', str(e.exception))
        self.write(segno_emu_tertiary=f'{TERTIARY}/emulator-5562')
        self.assertEqual(devices.resolve('tertiary').serial, 'emulator-5562')

    def test_same_serial_different_server_are_different_devices(self):
        self.write(segno_emu_secondary=f'{REMOTE}/emulator-5556')
        a, b = devices.resolve('primary'), devices.resolve('secondary')
        self.assertEqual(a.serial, b.serial)
        self.assertNotEqual((a.server, a.serial), (b.server, b.serial))

    def test_bad_values_and_names_fail_closed_without_echoing_the_value(self):
        for value in (REMOTE, 'http://x;rm/emu', f'{REMOTE}/emu lator', 'a b', f'{REMOTE}/'):
            self.write(segno_emu_secondary=value)
            with self.subTest(value=value):
                with self.assertRaises(devices.DeviceError) as e:
                    devices.resolve('secondary')
                self.assertNotIn('203.0.113.7', str(e.exception)); self.assertNotIn(';rm', str(e.exception))
        for name in ('emulator-5556', '', 'other', 'any-test'):   # any-test only with allow_any
            with self.subTest(name=name), self.assertRaises(devices.DeviceError):
                devices.resolve(name)

    def test_any_test_prefers_secondary_then_tertiary_then_primary(self):
        self.write(segno_emu_secondary=f'{REMOTE}/emulator-5560', segno_emu_tertiary=f'{TERTIARY}/emulator-5562')
        self.assertEqual(devices.resolve('any-test', allow_any=True).name, 'secondary')
        self.write(segno_emu_tertiary=f'{TERTIARY}/emulator-5562')
        self.assertEqual(devices.resolve('any-test', allow_any=True).name, 'tertiary')
        self.write()
        self.assertEqual(devices.resolve('any-test', allow_any=True).name, 'primary')
        self.assertEqual(devices.configured_test_roles(), [])

    def test_default_server_that_is_another_roles_server_is_refused(self):
        with mock.patch.dict(os.environ, {'ADB_SERVER_SOCKET': REMOTE}):
            with self.assertRaises(devices.DeviceError):
                devices.resolve('primary')
            self.assertEqual(devices.resolve('secondary').server, REMOTE)   # an explicit spec is fine

    def test_invalid_configuration_aborts_instead_of_looking_unconfigured(self):
        self.write(segno_emu_secondary='tcp:nonsense/emulator-5560')   # secondary invalid, tertiary absent
        with self.assertRaises(devices.DeviceError):
            devices.resolve('any-test', allow_any=True)               # must not fall back to primary
        with self.assertRaises(devices.DeviceError):
            devices.configured_test_roles()
        with self.assertRaises(devices.DeviceError):
            devices.resolve('primary')                                # any invalid role aborts every resolution
        r = subprocess.run(['bash', '-c', f'. {ROOT}/scripts/lib/devices.sh; segno_device_test_roles'], capture_output=True, text=True)
        self.assertEqual((r.returncode, r.stdout), (1, ''))
        self.assertNotIn('nonsense', r.stderr)

    def test_two_roles_with_the_same_server_and_serial_are_rejected(self):
        self.write(segno_emu_primary=f'{REMOTE}/emulator-5560', segno_emu_secondary=f'{REMOTE}/emulator-5560')
        for role in ('primary', 'secondary'):
            with self.assertRaises(devices.DeviceError) as e:
                devices.resolve(role)
            self.assertIn('same device', str(e.exception))
        r = subprocess.run(['bash', '-c', f'. {ROOT}/scripts/lib/devices.sh; segno_device_resolve secondary'], capture_output=True, text=True)
        self.assertEqual(r.returncode, 1); self.assertIn('same device', r.stderr)
        self.write(segno_emu_primary='emulator-5556', segno_emu_secondary=f'{OWN_SERVER}/emulator-5556')   # primary's default server IS OWN_SERVER
        with self.assertRaises(devices.DeviceError):
            devices.resolve('secondary')

    def test_bash_resolution_never_changes_the_frozen_default_server(self):
        self.write(segno_emu_secondary=f'{REMOTE}/emulator-5560', segno_emu_tertiary='emulator-5562')   # one explicit, one bare serial
        script = (f'. {ROOT}/scripts/lib/devices.sh; ( segno_device_resolve secondary ) >/dev/null; ( segno_device_resolve tertiary ) >/dev/null; '
                  'segno_device_resolve tertiary; echo "$ADB_SERVER_SOCKET"; segno_device_resolve secondary; echo "$ADB_SERVER_SOCKET"; '
                  'segno_device_resolve tertiary; echo "$ADB_SERVER_SOCKET"')
        out = subprocess.run(['bash', '-c', script], capture_output=True, text=True).stdout.split()
        self.assertEqual(out, [OWN_SERVER, REMOTE, OWN_SERVER])

    def test_bash_resolver_agrees_with_python(self):
        cases = [dict(), dict(segno_emu_primary='emulator-5554'), dict(segno_emu_primary='local/emulator-5554'),
                 dict(segno_emu_secondary=f'{REMOTE}/emulator-5562'),
                 dict(segno_emu_tertiary=f'{TERTIARY}/emulator-5564'), dict(segno_emu_secondary=REMOTE), dict(segno_emu_tertiary='nonsense/x'),
                 dict(segno_emu_tertiary=f'{TERTIARY}/emulator-5560', segno_emu_quaternary=f'{TERTIARY}/emulator-5562'),
                 dict(segno_emu_quaternary='emulator-5562'), dict(segno_emu_quaternary='nonsense/x'),
                 dict(segno_emu_tertiary=f'{TERTIARY}/emulator-5562', segno_emu_quaternary=f'{TERTIARY}/emulator-5562')]
        for case in cases:
            self.write(**case)
            for role in devices.ROLES:
                with self.subTest(case=sorted(case), role=role):
                    try:
                        t = devices.resolve(role); expected = f'{t.name} {t.serial} {t.server}'
                    except devices.DeviceError:
                        expected = 'ERR'
                    script = (f'. {ROOT}/scripts/lib/devices.sh; segno_device_resolve {role} 2>/dev/null || {{ echo ERR; exit 0; }}; '
                              'echo "$SEGNO_DEVICE_TARGET $SEGNO_DEVICE_SERIAL $ADB_SERVER_SOCKET"')
                    out = subprocess.run(['bash', '-c', script], capture_output=True, text=True).stdout.strip()
                    self.assertEqual(out, expected)

    def test_address_never_in_repr_describe_or_errors(self):
        t = devices.resolve('secondary')
        for text in (repr(t), t.describe()):
            self.assertNotIn('203.0.113.7', text)

    def test_cli_describe_prints_no_address(self):
        r = subprocess.run([sys.executable, str(ROOT / 'tools/common/devices.py'), 'describe', 'secondary'],
                           capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('emulator-5560', r.stdout)
        self.assertNotIn('203.0.113.7', r.stdout + r.stderr)

    def test_cli_status_shows_roles_state_and_lock_holder_without_address(self):
        locks = self.dir / 'locks'; (locks / 'segno-device-secondary.lock').mkdir(parents=True)
        (locks / 'segno-device-secondary.lock' / 'pid').write_text(f'{os.getpid()}\n')
        r = subprocess.run([sys.executable, str(ROOT / 'tools/common/devices.py'), 'status'], capture_output=True, text=True,
                           env={**os.environ, 'SEGNO_LOCK_DIR': str(locks)})
        self.assertEqual(r.returncode, 0, r.stderr)
        lines = r.stdout.splitlines()
        self.assertEqual(len(lines), 4)
        self.assertTrue(lines[0].startswith('primary: serial emulator-5556') and 'state device; lock free' in lines[0], lines[0])
        self.assertIn(f'lock held by pid {os.getpid()}', lines[1])
        self.assertEqual(lines[2], 'tertiary: not configured')
        self.assertEqual(lines[3], 'quaternary: not configured')
        self.assertNotIn('203.0.113.7', r.stdout + r.stderr)
        self.assertNotIn('198.51.100.2', r.stdout + r.stderr)

    def test_cli_status_never_prints_the_lock_holders_arguments(self):
        holder = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(30)', 'adb', '-H', '203.0.113.7', 'password=hunter2'])
        self.addCleanup(holder.kill)
        locks = self.dir / 'locks'; (locks / 'segno-device.lock').mkdir(parents=True)
        (locks / 'segno-device.lock' / 'pid').write_text(f'{holder.pid}\n')
        (locks / 'segno-device-tertiary.lock').mkdir()   # no pid file, older than 2 minutes: stale like with-lock.sh sees it
        os.utime(locks / 'segno-device-tertiary.lock', (0, 0))
        r = subprocess.run([sys.executable, str(ROOT / 'tools/common/devices.py'), 'status'], capture_output=True, text=True,
                           env={**os.environ, 'SEGNO_LOCK_DIR': str(locks), 'SEGNO_EMU_TERTIARY': 'local/emulator-5640'})
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn(f'lock held by pid {holder.pid}', r.stdout)
        self.assertIn('tertiary: serial emulator-5640', r.stdout)
        self.assertIn('lock stale (no pid', r.stdout)
        for secret in ('203.0.113.7', 'hunter2', '198.51.100.2'):
            self.assertNotIn(secret, r.stdout + r.stderr)

    def test_cli_status_without_adb_on_path_reports_instead_of_crashing(self):
        r = subprocess.run([sys.executable, str(ROOT / 'tools/common/devices.py'), 'status'], capture_output=True, text=True,
                           env={**os.environ, 'PATH': '/usr/bin:/bin', 'SEGNO_LOCK_DIR': str(self.dir)})
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('adb not on PATH', r.stdout)


class EmulatorScripts(Env):
    def run_script(self, *args, extra=None):
        (self.dir / 'segno-env.sh').write_text(':\n')   # stub toolchain file: never the developer's real profile
        env = dict(os.environ, SEGNO_WORK_ROOT=str(self.dir), **(extra or {}))
        env.pop('ADB_SERVER_SOCKET', None)
        return subprocess.run(['bash', str(ROOT / 'scripts/start-test-emulator.sh'), *args], env=env, capture_output=True,
                              text=True, timeout=60)

    def test_start_test_emulator_fails_closed_on_invalid_role_configuration(self):
        self.props.write_text('segno.emu.secondary=tcp:bad\n')
        r = self.run_script('Segno_Mac_Secondary', '5630')
        self.assertEqual(r.returncode, 2, r.stderr)
        self.assertIn('cannot resolve the primary role', r.stderr)
        self.assertEqual(self.calls(), [])

    def test_start_test_emulator_refuses_the_primary_serial_and_adb_overrides(self):
        r = self.run_script('Segno_Mac_Secondary', '5556')
        self.assertEqual(r.returncode, 2, r.stderr)
        self.assertIn('primary', r.stderr)
        r = self.run_script('Segno_Mac_Secondary', '5630', extra={'ANDROID_ADB_SERVER_ADDRESS': '203.0.113.7'})
        self.assertEqual(r.returncode, 2, r.stderr)
        self.assertEqual(self.calls(), [])


class Redaction(Env):
    def test_redact_scrubs_address_forms(self):
        t = devices.resolve('secondary')
        text = f'cannot connect to daemon at {REMOTE}: failed to connect to \'203.0.113.7:5037\' host 203.0.113.7'
        self.assertNotIn('203.0.113.7', t.redact(text))
        self.assertEqual(devices.resolve('primary').redact('x'), 'x')

    def test_exec_cli_redacts_adb_errors(self):
        (self.dir / 'bin' / 'adb').write_text(f'#!/bin/sh\necho "cannot connect to daemon at {REMOTE}" >&2\nexit 1\n')
        r = subprocess.run([sys.executable, str(ROOT / 'tools/common/devices.py'), 'exec', 'secondary', '--', 'get-state'],
                           capture_output=True, text=True)
        self.assertEqual(r.returncode, 1)
        self.assertNotIn('203.0.113.7', r.stdout + r.stderr)
        self.assertIn('<remote>', r.stderr)


class Policy(Env):
    """Guard bypasses via options and shell wrappers, frozen server, central redaction."""
    SETTINGS_SHAPES = [   # allowed only on a test role resolved with allow_settings=True
        ('shell', 'settings', 'put', 'system', 'font_scale', '2.0'), ('shell', 'settings', '--user', '0', 'put', 'system', 'font_scale', '2.0'),
        ('shell', 'settings --user current put secure x 1'), ('shell', 'settings', 'delete', 'system', 'font_scale'),
        ('shell', 'settings', 'reset', 'global', 'x'), ('shell', 'wm', 'size', '1080x1920'), ('shell', 'wm', 'density', 'reset'),
        ('shell', 'cmd', 'uimode', 'night', 'yes'), ('shell', 'cmd', 'connectivity', 'airplane-mode', 'enable'),
        ('shell', 'svc wifi disable'), ('shell', 'svc', 'data', 'enable'),
        ('shell', 'am', 'instrument', '-w', '--no-window-animation', 'io.github.segno_app.android.dl1.test/io.github.segno_app.android.SegnoTestRunner'),  # animation scales to 0
        ('shell', 'dumpsys', 'battery', 'unplug'), ('shell', 'dumpsys', 'battery', 'reset'), ('shell', 'dumpsys', 'batterystats', '--reset'),  # BAT-1a
    ]
    REFUSED_EVERYWHERE = [   # not in the allowlist for any role, even with allow_settings
        ('shell', 'pm', 'grant', 'io.github.segno_app.android', 'android.permission.POST_NOTIFICATIONS'), ('shell', 'pm', 'grant', 'android.permission.X'),
        ('shell', 'pm', 'revoke', 'io.github.segno_app.android', 'android.permission.POST_NOTIFICATIONS'), ('shell', 'am', 'crash', 'io.github.segno_app.android'),
        ('shell', 'pm', 'create-user', 'SegnoTest'), ('shell', 'dumpsys', 'deviceidle', 'force-idle'), ('shell', 'dumpsys', 'battery', 'set', 'level', '5'),
        ('shell', 'cmd', '-w', 'overlay', 'enable', 'x'), ('shell', 'pm', '--user', '0', 'disable-user', 'com.android.chrome'),
        ('shell', 'am', 'set-debug-app', 'x'), ('shell', 'content', 'insert', '--uri', 'content://settings/system'),
        ('shell', 'appops', 'set', 'p', 'WRITE_SETTINGS', 'allow'), ('shell', 'settings', 'bogus'), ('shell', 'setprop', 'a', 'b'),
        ('shell', 'svc', 'power', 'stayon', 'true'), ('shell', 'svc', 'usb', 'setFunctions', 'mtp'), ('shell', 'svc', 'wifi', 'bogus'),
        ('shell', 'cmd', 'connectivity', 'airplane-mode', 'toggle'), ('shell', 'cmd', 'connectivity', 'set-chain3-enabled', 'true'),
        ('root',), ('reboot',), ('shell', 'monkey', '-p', 'io.github.segno_app.android.x', '1'),
        ('shell', 'am', 'start', '-a', 'android.settings.SETTINGS'), ('shell', 'am', 'broadcast', '-a', 'x'), ('shell', 'rm', '-r', '/sdcard/Download'),
        ('shell', 'rm', '/sdcard/qa-tmp-x/../Download'), ('shell', 'cat', '/data/data/io.github.segno_app.android/databases/x'), ('shell', 'run-as', 'io.github.segno_app.android', 'ls'),
        ('shell', 'run-as', 'io.github.segno_app.android.x', 'cat', '/data/x'), ('shell', 'am', 'force-stop', 'io.github.segno_app.android'),
        ('shell', 'am', 'instrument', '-w', 'io.github.segno_app.android/androidx.test.runner.AndroidJUnitRunner'),
        ('shell', 'pm', 'clear', 'io.github.segno_app.android'), ('shell', 'pm', 'clear', 'com.android.chrome'), ('uninstall', 'com.android.chrome'),
        ('shell', 'screencap', '-p', '/data/x.png'), ('shell', 'logcat', '-f', '/sdcard/x'), ('push', '/tmp/a', '/sdcard/Download/a'),
        ('pull', '/data/data/x', '/tmp/y'), ('connect', 'x'), ('kill-server',), ('start-server',), ('tcpip', '5555'), ('emu', 'kill'),
        ('shell', 'pm', 'path'), ('shell', 'dumpsys', 'unknownservice'),
        ('shell', 'dumpsys', 'batterystats', '--write'), ('shell', 'dumpsys', 'batterystats', 'enable', 'full-wake-history'),
        ('shell', 'dumpsys', 'batterystats', '--settings'), ('shell', 'dumpsys', 'battery', 'set', 'ac', '0'),
    ]
    UNSUPPORTED = [
        ('shell', 'sh -c "pm clear io.github.segno_app.android"'), ('shell', 'sh', '-c', 'settings put system a 1'),
        ('shell', 'bash -c ls'), ('shell', 'getprop a; settings put system a 1'), ('shell', 'ls && pm clear io.github.segno_app.android'),
        ('shell', 'ls || ls'), ('shell', 'echo $(pm clear io.github.segno_app.android)'), ('shell', 'echo `pm clear io.github.segno_app.android`'),
        ('shell', 'ls | cat'), ('shell', 'cat x > y'), ('shell', "pm clear 'io.github.segno_app.android'"), ('shell', 'pm clear "io.github.segno_app.android"'),
        ('shell', 'pm clear io.github.segno_app.android\\nls'), ('shell',), ('shell', 'su 0 ls'), ('shell', 'env A=b ls'), ('exec-out', 'sh -c ls'),
        ('shell', 'time pm clear io.github.segno_app.android'), ('shell', 'xargs pm clear'), ('shell', 'eval ls'),
    ]
    ALLOWED = [   # allowlisted shapes, on every role
        ('get-state',), ('devices',), ('shell', 'getprop', 'ro.build.version.release'), ('shell', 'getprop'), ('shell', 'settings', 'get', 'system', 'font_scale'),
        ('shell', 'settings', '--user', '0', 'get', 'system', 'x'), ('shell', 'wm', 'size'), ('shell', 'wm', 'density'),
        ('shell', 'pm', 'list', 'packages', 'io.github.segno_app.android'), ('shell', 'pm', 'list', 'packages', '-3'), ('shell', 'pm', 'path', 'io.github.segno_app.android'),
        ('shell', 'dumpsys', 'media_session'), ('shell', 'dumpsys', 'activity', 'top'), ('shell', 'dumpsys', 'battery'),
        ('shell', 'cmd', 'statusbar', 'collapse'), ('shell', 'input', 'keyevent', 'KEYCODE_HOME'), ('shell', 'input', 'tap', '10', '20'),
        ('shell', 'input', 'swipe', '540', '1900', '540', '400', '300'), ('shell', 'input', 'text', 'abc'),
        ('shell', 'am', 'start', '-n', 'io.github.segno_app.android.dl1/io.github.segno_app.android.MainActivity'), ('shell', 'am', 'force-stop', 'io.github.segno_app.android.dl1'),
        ('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', 'io.github.segno_app.android.A#b', 'io.github.segno_app.android.dl1.test/io.github.segno_app.android.SegnoTestRunner'),
        ('shell', 'am', 'instrument', '-w', '-r', '-e', 'baseline', 'true', 'io.github.segno_app.benchmark/androidx.test.runner.AndroidJUnitRunner'),
        ('shell', 'pm', 'grant', 'io.github.segno_app.android.dl1', 'android.permission.POST_NOTIFICATIONS'), ('shell', 'pm', 'uninstall', 'io.github.segno_app.android.dl1.test'),
        ('shell', 'pm', 'clear', 'io.github.segno_app.android.dl1'), ('uninstall', 'io.github.segno_app.android.dl1.test'), ('uninstall', '-k', 'io.github.segno_app.android.dl1'),
        ('shell', 'run-as', 'io.github.segno_app.android.dl1', 'ls', 'files'), ('shell', 'run-as', 'io.github.segno_app.android.dl1', 'touch', 'files/x-ack'),
        ('shell', 'run-as', 'io.github.segno_app.android.dl1', 'rm', 'files/x'), ('exec-out', 'run-as', 'io.github.segno_app.android.dl1', 'cat', 'files/x.png'),
        ('exec-out', 'screencap', '-p'), ('shell', 'screencap', '-p', '/sdcard/qa-tmp-a.png'),
        ('shell', '-n', 'screenrecord', '--time-limit', '5', '/sdcard/qa-tmp-a.mp4'), ('logcat', '-d', '-s', 'X:W', '*:S'), ('logcat', '-c'),
        ('shell', 'logcat', '-d'), ('shell', 'rm', '-f', '/sdcard/qa-tmp-a.mp4'), ('shell', 'rm', '/sdcard/qa-tmp-*'),
        ('pull', '/sdcard/Android/media/x', '/tmp/y'), ('shell', 'ls', '/sdcard/Android/data/io.github.segno_app.android.dl1/files'),
        ('shell', 'pidof', 'io.github.segno_app.android.dl1'),
        ('shell', 'dumpsys', 'batterystats'), ('shell', 'dumpsys', 'batterystats', '--charged', 'io.github.segno_app.android.bat1a'),  # BAT-1a reads
    ]

    def test_settings_shapes_need_a_test_role_resolved_with_allow_settings(self):
        for args in self.SETTINGS_SHAPES:
            with self.subTest(args=args):
                for role in ('primary', 'secondary'):
                    with self.assertRaises(devices.DeviceError):
                        devices.resolve(role).adb(*args)   # no allow_settings: refused on every role
                with self.assertRaises(devices.DeviceError):
                    devices.resolve('primary', allow_settings=True)   # never on primary
                devices.resolve('secondary', allow_settings=True).adb(*args)

    def test_am_instrument_no_window_animation_changes_animation_scales_and_needs_settings_authorisation(self):
        args = ('shell', 'am', 'instrument', '-w', '--no-window-animation', 'io.github.segno_app.android.dl1.test/io.github.segno_app.android.SegnoTestRunner')
        for role in ('primary', 'secondary'):
            with self.subTest(role=role), self.assertRaises(devices.DeviceError):
                devices.resolve(role).adb(*args)
        with self.assertRaises(devices.DeviceError):
            devices.resolve('primary', allow_settings=True).adb(*args)    # primary never gets a settings target
        devices.resolve('secondary', allow_settings=True).adb(*args)
        devices.resolve('primary').adb('shell', 'am', 'instrument', '-w', '-r', 'io.github.segno_app.android.dl1.test/io.github.segno_app.android.SegnoTestRunner')   # the plain form still works

    @staticmethod
    def owner_app_shape(args):
        """Shapes refused only because they name the owner's io.github.segno_app.android: the same shape with an isolated
        package is allowed. Allowed on primary."""
        if not any(a.split('/')[0].removesuffix('.test') == 'io.github.segno_app.android' for a in args[1:]):
            return False
        swapped = [re.sub(r'^io\.github\.segno_app\.android(?=$|\.test$|/|\.test/)', 'io.github.segno_app.android.dl1', a) for a in args]
        try:
            devices.check_allowed(devices.resolve('secondary'), swapped)
            return True
        except devices.DeviceError:
            return False

    def test_everything_outside_the_allowlist_is_refused_on_every_role_even_with_allow_settings(self):
        before = len(self.calls())
        for args in self.REFUSED_EVERYWHERE:
            targets = [devices.resolve('secondary'), devices.resolve('secondary', allow_settings=True)]
            if not self.owner_app_shape(args):
                targets.append(devices.resolve('primary'))
            for target in targets:
                with self.subTest(args=args, target=target.name, settings=target.allow_settings), self.assertRaises(devices.DeviceError):
                    target.adb(*args)
        self.assertEqual(len(self.calls()), before)

    def test_the_app_may_be_changed_on_primary_only(self):
        os.environ.pop('ADB_SERVER_SOCKET')   # the owner's primary: plain local adb server (restored by Env's patch)
        shapes = [args for args in self.REFUSED_EVERYWHERE if self.owner_app_shape(args)]
        removing = [args for args in shapes if 'clear' in args or 'uninstall' in args]
        self.assertTrue(removing and any('force-stop' in args for args in shapes), shapes)
        for args in shapes:
            if args in removing:
                continue
            with self.subTest(args=args):
                devices.resolve('primary').adb(*args)
                with self.assertRaises(devices.DeviceError):
                    devices.resolve('secondary').adb(*args)
        # The owner's app is never uninstalled or cleared, also on the primary (apk_guard.OWNER_APP).
        for args in removing + [('uninstall', 'io.github.segno_app.android'), ('shell', 'pm', 'clear', 'io.github.segno_app.android'),
                                ('shell', 'pm', 'uninstall', 'io.github.segno_app.android'),
                                ('uninstall', 'io.github.segno_app.android.test')]:
            with self.subTest(args=args), self.assertRaises(devices.DeviceError):
                devices.resolve('primary').adb(*args)
        with mock.patch.dict(os.environ, {'SEGNO_EMU_PRIMARY': 'local/emulator-5554'}):
            with self.assertRaises(devices.DeviceError):
                devices.resolve('primary').adb('shell', 'am', 'force-stop', 'io.github.segno_app.android')   # only on the primary's own emulator serial
        apk = self.dir / 'x.apk'; apk.write_bytes(b'x')
        devices.register_verified_apk(apk, 'io.github.segno_app.android')
        devices.resolve('primary').adb('install', '-r', str(apk))
        with self.assertRaises(devices.DeviceError):
            devices.resolve('secondary').adb('install', '-r', str(apk))
        segno = self.dir / 'segno.apk'; segno.write_bytes(b's')
        devices.register_verified_apk(segno, 'io.github.segno_app.android')
        devices.resolve('primary').adb('install', '-r', str(segno))
        with self.assertRaises(devices.DeviceError):
            devices.resolve('secondary').adb('install', '-r', str(segno))
        # an instrumentation APK verified for primary may not be installed elsewhere (it targets the protected app)
        bench = self.dir / 'bench.apk'; bench.write_bytes(b'b')
        devices.register_verified_apk(bench, 'io.github.segno_app.benchmark', instruments='io.github.segno_app.android')
        devices.resolve('primary').adb('install', str(bench))
        with self.assertRaises(devices.DeviceError):
            devices.resolve('secondary').adb('install', str(bench))
        run = ('shell', 'am', 'instrument', '-w', 'io.github.segno_app.benchmark/androidx.benchmark.junit4.AndroidBenchmarkRunner')
        devices.resolve('primary').adb(*run)
        with self.assertRaises(devices.DeviceError):
            devices.resolve('secondary').adb(*run)   # an installed runner targeting io.github.segno_app.android never runs elsewhere

    def test_the_app_exception_needs_the_plain_local_server(self):
        # Env sets an inherited ADB_SERVER_SOCKET: primary then lives on that server and the exception does not apply
        for env in ({}, {'SEGNO_EMU_PRIMARY': 'tcp:203.0.113.99:5037/emulator-5556'}):
            with self.subTest(env=env), mock.patch.dict(os.environ, env):
                with self.assertRaises(devices.DeviceError):
                    devices.resolve('primary').adb('shell', 'am', 'force-stop', 'io.github.segno_app.android')
        os.environ.pop('ADB_SERVER_SOCKET')
        with mock.patch.dict(os.environ, {'ANDROID_ADB_SERVER_ADDRESS': '203.0.113.99'}), self.assertRaises(devices.DeviceError):
            devices.resolve('primary').adb('shell', 'am', 'force-stop', 'io.github.segno_app.android')
        devices.resolve('primary').adb('shell', 'am', 'force-stop', 'io.github.segno_app.android')

    def test_unsupported_shell_forms_refused_everywhere(self):
        before = len(self.calls())
        for args in self.UNSUPPORTED:
            for name in ('primary', 'secondary'):
                with self.subTest(args=args, target=name), self.assertRaises(devices.DeviceError):
                    devices.resolve(name).adb(*args)
        self.assertEqual(len(self.calls()), before)

    def test_allowlisted_shapes_pass_on_every_role(self):
        bench = self.dir / 'bench.apk'; bench.write_bytes(b'b')   # the benchmark runner runs only once verified with its target
        devices.register_verified_apk(bench, 'io.github.segno_app.benchmark', instruments='io.github.segno_app.android.fx3')
        for args in self.ALLOWED:
            for name in ('primary', 'secondary'):
                with self.subTest(args=args, target=name):
                    devices.resolve(name).adb(*args)

    def test_nc_is_allowed_only_as_a_bounded_connect_probe(self):
        t = devices.resolve('secondary')
        t.adb('shell', 'nc', '-z', '-w', '5', 'qa.invalid', '4533')
        for args in (('shell', 'nc', 'qa.invalid', '4533'), ('shell', 'nc', '-l', '-p', '9'), ('shell', 'nc', '-z', '-w', '99', 'h', '1'),
                     ('shell', 'nc', '-z', '-w', '5', 'h;id', '1'), ('shell', 'nc', '-z', '-w', '5', 'h', '70000'),
                     ('shell', 'nc', '-z', '-w', '5', 'h', '80', '-e', 'sh'), ('shell', 'nc', '-z', '-w', '5', '-l', '80'),
                     ('shell', 'nc', '-z', '-w', '5', '-lp9', '80'), ('shell', 'nc', '-z', '-w', '5', '.x', '80')):
            with self.subTest(args=args), self.assertRaises(devices.DeviceError):
                t.adb(*args)

    def test_qa_endpoint_reads_the_properties_key_without_printing(self):
        self.props.write_text('segno.qa.url=http://qa.invalid:4533\n')
        self.assertEqual(devices.qa_endpoint(), ('qa.invalid', 4533))
        self.props.write_text('segno.qa.url=https://qa.invalid\n')
        self.assertEqual(devices.qa_endpoint(), ('qa.invalid', 443))
        for bad in ('', 'segno.qa.url=not a url\n', 'segno.qa.url=http://h;x:1\n', 'segno.qa.url=http://-l:80\n'):
            self.props.write_text(bad)
            self.assertIsNone(devices.qa_endpoint())

    def test_qa_reachable_uses_the_device_exit_status_and_none_without_config(self):
        t = devices.resolve('secondary')
        self.assertIsNone(devices.qa_reachable(t))   # no QA key
        self.props.write_text('segno.qa.url=http://qa.invalid:4533\n')
        self.assertTrue(devices.qa_reachable(t))
        self.assertTrue(any('nc -z -w 5 qa.invalid 4533' in l for l in self.calls()))
        with mock.patch.object(devices.Target, 'adb', return_value=subprocess.CompletedProcess([], 1, '', 'nc: connect: refused')):
            self.assertFalse(devices.qa_reachable(t))
        with mock.patch.object(devices.Target, 'adb', side_effect=subprocess.TimeoutExpired('adb', 1)):
            self.assertFalse(devices.qa_reachable(t))

    def test_qa_reachable_without_nc_is_unknown_not_unreachable(self):
        t = devices.resolve('secondary')
        self.props.write_text('segno.qa.url=http://qa.invalid:4533\n')
        with mock.patch.object(devices.Target, 'adb', return_value=subprocess.CompletedProcess([], 127, '', 'nc: not found')):
            self.assertIsNone(devices.qa_reachable(t))

    def test_probe_state_separates_down_from_a_probe_that_cannot_run(self):
        t = devices.resolve('secondary')
        self.assertEqual(devices.probe_state(t), 'up')
        with mock.patch.dict(os.environ, {'FAKE_DOWN': 'emulator-5560'}):
            self.assertEqual(devices.probe_state(t), 'down')
        with mock.patch.object(devices.Target, 'adb', side_effect=FileNotFoundError('adb')):
            self.assertEqual(devices.probe_state(t), 'error')
        with mock.patch.object(devices.Target, 'adb', side_effect=subprocess.TimeoutExpired('adb', 1)):
            self.assertEqual(devices.probe_state(t), 'down')

    def test_is_reachable(self):
        self.assertTrue(devices.is_reachable(devices.resolve('secondary')))
        with mock.patch.dict(os.environ, {'FAKE_DOWN': 'emulator-5560'}):
            self.assertFalse(devices.is_reachable(devices.resolve('secondary')))

    def test_install_only_accepts_paths_apk_guard_registered_and_unchanged(self):
        apk = self.dir / 'app.apk'; apk.write_bytes(b'x')
        t = devices.resolve('secondary')
        for args in (('install', '-r', str(apk)), ('install', str(apk)), ('install-multiple', str(apk)), ('install', '-r', '-t', 'relative.apk')):
            with self.subTest(args=args), self.assertRaises(devices.DeviceError):
                t.adb(*args)   # never verified
        devices.register_verified_apk(apk, 'io.github.segno_app.android.dl1')
        t.adb('install', '-r', '-t', str(apk))
        t.adb('install', '-r', str(self.dir / '.' / 'app.apk'))   # same file, another spelling
        apk.write_bytes(b'changed contents')
        with self.assertRaises(devices.DeviceError):
            t.adb('install', '-r', str(apk))                    # modified after verification
        other = self.dir / 'other.apk'; other.write_bytes(b'y')
        devices.register_verified_apk(other, 'io.github.segno_app.android')
        with self.assertRaises(devices.DeviceError):
            t.adb('install', '-r', str(other))                  # a verified protected package is still refused
        for bad in (('install', '-r', '--user', '0', str(apk)), ('install', '-p', str(apk))):
            with self.assertRaises(devices.DeviceError):
                t.adb(*bad)

    def test_apk_guard_registers_what_it_verified_by_manifest_not_by_name(self):
        apk = self.dir / 'io.github.segno_app.android.dl1.apk'; apk.write_bytes(b'x')
        # A fake APK (the manifest check has its own tests in test_apk_guard.py).
        with mock.patch.object(apk_guard, '_check', lambda *a, **k: None):
            app, _ = apk_guard.verify('io.github.segno_app.android.dl1', apk)
        devices.resolve('secondary').adb('install', '-r', str(app))
        other = self.dir / 'unverified.apk'; other.write_bytes(b'x')
        with self.assertRaises(devices.DeviceError):
            devices.resolve('secondary').adb('install', '-r', str(other))

    def test_caller_transport_overrides_rejected(self):
        t = devices.resolve('secondary')
        for args in (('-s', 'emulator-5556', 'devices'), ('-H', 'x', 'devices'), ('-P', '1', 'devices'), ('-d', 'devices'),
                     ('connect', 'x'), ('kill-server',), ('start-server',), ('tcpip', '5555')):
            with self.subTest(args=args), self.assertRaises(devices.DeviceError):
                t.adb(*args)
        with self.assertRaises(devices.DeviceError):
            t.adb('devices', env={'ADB_SERVER_SOCKET': 'tcp:198.51.100.9:5037'})
        with self.assertRaises(devices.DeviceError):
            t.adb('devices', stderr=subprocess.STDOUT)
        self.assertEqual(self.calls(), [])

    def test_server_is_frozen_at_resolve(self):
        with mock.patch.dict(os.environ):
            os.environ.pop('ADB_SERVER_SOCKET')
            t = devices.resolve('primary')   # the adb default
            os.environ['ADB_SERVER_SOCKET'] = REMOTE   # changed after resolve
            os.environ['ANDROID_ADB_SERVER_ADDRESS'] = 'elsewhere'
            env = t.env()
            self.assertNotIn('ADB_SERVER_SOCKET', env)
            self.assertNotIn('ANDROID_ADB_SERVER_ADDRESS', env)
            t.adb('devices')
        self.assertTrue(self.calls()[-1].startswith('SERVER=default '), self.calls()[-1])
        a = devices.resolve('secondary')
        with mock.patch.dict(os.environ, {'ADB_SERVER_SOCKET': OWN_SERVER}):
            self.assertEqual(a.env()['ADB_SERVER_SOCKET'], REMOTE)

    def test_output_is_captured_and_redacted_centrally(self):
        (self.dir / 'bin' / 'adb').write_text(f'#!/bin/sh\necho "out {REMOTE}"\necho "err 203.0.113.7:5037" >&2\nexit 3\n')
        t = devices.resolve('secondary')
        code = ('import sys; sys.path.insert(0, %r); import devices; t = devices.resolve("secondary")\n'
                'r = t.adb("devices"); print(r.returncode, r.stdout, r.stderr)\n'
                'try: t.adb("devices", check=True)\nexcept Exception as e: print(repr(e.stderr), file=sys.stderr)\n') % str(ROOT / 'tools/common')
        r = subprocess.run([sys.executable, '-c', code], capture_output=True, text=True, env=os.environ.copy())
        self.assertNotIn('203.0.113.7', r.stdout + r.stderr)
        self.assertIn('<remote>', r.stdout)
        self.assertIn('3 ', r.stdout)
        res = t.adb('devices', text=True)
        self.assertEqual(res.stdout.strip(), 'out <remote>')
        raw = t.adb('devices')
        self.assertIsInstance(raw.stdout, bytes); self.assertNotIn(b'203.0.113.7', raw.stdout + raw.stderr)
        with self.assertRaises(subprocess.CalledProcessError) as e:
            t.adb('devices', check=True)
        self.assertNotIn(b'203.0.113.7', e.exception.stderr)

    def test_timeout_exception_is_redacted(self):
        (self.dir / 'bin' / 'adb').write_text(f'#!/bin/sh\necho "x {REMOTE}" >&2\nsleep 5\n')
        with self.assertRaises(subprocess.TimeoutExpired) as e:
            devices.resolve('secondary').adb('devices', timeout=1)
        self.assertNotIn(b'203.0.113.7', (e.exception.stderr or b'') + (e.exception.output or b''))

    def test_env_override_wins_over_properties_and_java_format_is_read(self):
        self.props.write_text('segno.emu.secondary : tcp:198.51.100.77:5037/emulator-5560\n')
        self.assertEqual(devices.resolve('secondary').server, 'tcp:198.51.100.77:5037')
        with mock.patch.dict(os.environ, {'SEGNO_EMU_SECONDARY': 'tcp:198.51.100.88:5037/emulator-5560'}):
            self.assertEqual(devices.resolve('secondary').server, 'tcp:198.51.100.88:5037')
        self.props.write_text('')
        with mock.patch.dict(os.environ, {'SEGNO_EMU_SECONDARY': 'tcp:198.51.100.88:5037/emulator-5560'}):
            self.assertEqual(devices.resolve('secondary').server, 'tcp:198.51.100.88:5037')   # no properties file entry needed
        with mock.patch.dict(os.environ, {'SEGNO_EMU_SECONDARY': 'nonsense/emulator-5560'}), self.assertRaises(devices.DeviceError) as e:
            devices.resolve('secondary')
        self.assertNotIn('nonsense', str(e.exception))

    def test_no_inherited_stdout_or_stderr_anywhere(self):
        t = devices.resolve('secondary')
        code = ('import sys; sys.path.insert(0, %r); import devices; t = devices.resolve("secondary")\n'
                't.adb("devices", stdout=None); t.popen("devices", stdout=None, stderr=None).wait(); t.popen("devices").wait()\n') % str(ROOT / 'tools/common')
        (self.dir / 'bin' / 'adb').write_text(f'#!/bin/sh\necho "out {REMOTE}"\necho "err {REMOTE}" >&2\n')
        r = subprocess.run([sys.executable, '-c', code], capture_output=True, text=True, env=os.environ.copy())
        self.assertEqual((r.stdout, r.stderr), ('', ''), r.stderr)   # nothing reached this process's own streams
        for stream in (sys.stdout, sys.stderr, 1, 2):
            with self.assertRaises(devices.DeviceError):
                t.popen('devices', stdout=stream)
            with self.assertRaises(devices.DeviceError):
                t.adb('devices', stdout=stream)
        with self.assertRaises(devices.DeviceError):
            t.popen('devices', stderr=sys.stderr)
        log = self.dir / 'log.txt'
        with log.open('wb') as f:
            t.popen('devices', stdout=f, stderr=subprocess.STDOUT).wait()
        self.assertIn(REMOTE.encode(), log.read_bytes())   # a file the caller owns is scrubbed with redact_file
        t.redact_file(log)
        self.assertNotIn(b'203.0.113.7', log.read_bytes())

    def test_fx3_scrubs_its_log_in_the_finally_block(self):
        src = (ROOT / 'tools/fx-3/device-check.py').read_text()
        self.assertGreater(src.index("TARGET.redact_file", src.index('finally:')), src.index('finally:'))

    def test_popen_checks_and_uses_target_env(self):
        t = devices.resolve('secondary')
        with self.assertRaises(devices.DeviceError):
            t.popen('shell', 'sh -c ls')
        t.popen('shell', 'getprop', 'a', stdout=subprocess.DEVNULL).wait()
        self.assertIn(f'SERVER={REMOTE} SERIAL=emulator-5560', self.calls()[-1])


class Adb(Env):
    def test_adb_runs_with_target_server_and_serial_only(self):
        devices.resolve('secondary').adb('shell', 'getprop', 'ro.build.version.release', capture_output=True)
        devices.resolve('primary').adb('devices', capture_output=True)
        self.assertEqual(self.calls(), [
            f'SERVER={REMOTE} SERIAL=emulator-5560 ARGS=-s emulator-5560 shell getprop ro.build.version.release',
            f'SERVER={OWN_SERVER} SERIAL=emulator-5556 ARGS=-s emulator-5556 devices'])

    def test_protected_set_matches_apk_guard(self):
        self.assertEqual(devices.PROTECTED, apk_guard.PROTECTED)

    def test_installed_packages_runs_on_resolved_device(self):
        with mock.patch.dict(os.environ, {'FAKE_PACKAGES': 'package:io.github.segno_app.android.a\\npackage:io.github.segno_app.android.a.test\\n'}):
            self.assertEqual(devices.installed_packages(devices.resolve('secondary')),
                             ['io.github.segno_app.android.a', 'io.github.segno_app.android.a.test'])
        self.assertIn(f'SERVER={REMOTE} SERIAL=emulator-5560 ARGS=-s emulator-5560 shell pm list packages', self.calls()[0])


class Guard(Env):
    def test_device_none_without_target_is_legacy(self):
        self.assertIsNone(apk_guard.device())

    def test_env_target_resolved_and_unconfigured_target_exits(self):
        with mock.patch.dict(os.environ, {'SEGNO_DEVICE_TARGET': 'secondary'}):
            self.assertEqual(apk_guard.device().name, 'secondary')
        self.props.write_text('')
        with self.assertRaises(SystemExit) as e:
            apk_guard.device('secondary')
        self.assertIn('apk_guard:', str(e.exception))

    def test_system_settings_run_refused_on_primary_even_without_a_named_target(self):
        for target in (None, 'primary'):
            with self.subTest(target=target), self.assertRaises(SystemExit) as e:
                apk_guard.device(target, system_settings=True)
            self.assertIn('primary', str(e.exception))
        self.assertEqual(apk_guard.device('secondary', system_settings=True).name, 'secondary')

    def test_production_refused_for_every_target_and_entry_point(self):
        os.environ.pop('ADB_SERVER_SOCKET')
        for pkg in ('io.github.segno_app.android', 'io.github.segno_app.android.test'):
            for target in (None, 'primary', 'secondary'):
                with self.subTest(pkg=pkg, target=target):
                    with self.assertRaises(SystemExit):
                        apk_guard.require_isolated(pkg, target=target)   # never uninstalled or cleared, also on primary
                    if target == 'primary':
                        continue   # installing over it is allowed on primary, see test_the_app_installs_on_primary_only
                    with self.assertRaises(SystemExit):
                        apk_guard.verify(pkg, 'a.apk', target=target)

    def test_the_app_installs_on_primary_only(self):
        os.environ.pop('ADB_SERVER_SOCKET')
        for pkg in ('io.github.segno_app.android', 'io.github.segno_app.android.test'):
            self.assertTrue(apk_guard._owner_app_ok(pkg, apk_guard.device('primary')))
            with mock.patch.dict(os.environ, {'SEGNO_EMU_PRIMARY': 'local/emulator-5554'}):
                self.assertFalse(apk_guard._owner_app_ok(pkg, apk_guard.device('primary')))   # only the primary's own emulator serial
            self.assertFalse(apk_guard._owner_app_ok(pkg, apk_guard.device('secondary')))
        with self.assertRaises(SystemExit):
            apk_guard.verify('io.github.segno_app.android', 'a.apk', target='primary', system_settings=True)   # settings stay refused

    def test_leftovers_checked_on_resolved_device(self):
        with mock.patch.dict(os.environ, {'FAKE_PACKAGES': 'package:io.github.segno_app.android\\n'}):
            self.assertEqual(apk_guard.assert_no_segno_packages('primary'), [])  # the protected packages are not leftovers
        with mock.patch.dict(os.environ, {'FAKE_PACKAGES': 'package:io.github.segno_app.android.dl1.test\\n'}):
            with self.assertRaises(SystemExit) as e:
                apk_guard.assert_no_segno_packages('secondary')
            self.assertIn('io.github.segno_app.android.dl1.test', str(e.exception))
        self.assertTrue(all(l.startswith(('SERVER=' + OWN_SERVER, 'SERVER=' + REMOTE)) for l in self.calls()))


class Locks(Env):
    def run_lock(self, name, *cmd, lockdir=None, extra=None):
        env = dict(os.environ, SEGNO_LOCK_DIR=str(lockdir or self.dir / 'locks'), **(extra or {}))
        return subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), name, *cmd], env=env, capture_output=True, text=True, timeout=60)

    def test_device_is_primary_and_exports_target_env(self):
        r = self.run_lock('device', 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET $SEGNO_DEVICE_SERIAL $ANDROID_SERIAL $ADB_SERVER_SOCKET"')
        self.assertEqual(r.stdout.split(), ['primary', 'emulator-5556', 'emulator-5556', OWN_SERVER], r.stderr)

    def test_secondary_exports_remote_server_and_5560(self):
        r = self.run_lock('device:secondary', 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET $ANDROID_SERIAL"; [ "$ADB_SERVER_SOCKET" = ' + REMOTE + ' ] && echo remote')
        self.assertEqual(r.stdout.split(), ['secondary', 'emulator-5560', 'remote'], r.stderr)

    def test_lock_names_include_the_target_and_targets_are_separate_queues(self):
        locks = self.dir / 'locks'
        inner = f'ls {locks}'
        names = {}
        for lock in ('device', 'device:primary', 'device:secondary'):
            names[lock] = self.run_lock(lock, 'bash', '-c', inner).stdout.split()
        self.assertEqual(names['device'], ['segno-device.lock'])  # the pre-targets name: old and new with-lock.sh exclude each other
        self.assertEqual(names['device:primary'], ['segno-device.lock'])  # `device` and `device:primary` are one queue
        self.assertEqual(names['device:secondary'], ['segno-device-secondary.lock'])
        self.assertEqual(list(locks.iterdir()), [])  # released

    def test_holding_secondary_does_not_block_primary(self):
        # inside the secondary lock, a primary lock request is granted at once (separate lock directory)
        # (the env there carries the secondary server, so primary is refused by the safety check: use a clean env)
        locks = self.dir / 'locks'
        script = (f'SEGNO_LOCK_DIR={locks} SEGNO_PROPERTIES={self.props} ADB_SERVER_SOCKET={OWN_SERVER} '
                  f'{ROOT}/scripts/with-lock.sh device echo primary-ran')
        r = self.run_lock('device:secondary', 'bash', '-c', script)
        self.assertEqual((r.returncode, r.stdout.strip()), (0, 'primary-ran'), r.stderr)

    def test_empty_explicit_target_is_rejected(self):
        r = self.run_lock('device:', 'echo', 'ran')
        self.assertEqual((r.returncode, r.stdout), (2, ''))
        self.assertIn('empty device target', r.stderr)
        self.assertEqual(list((self.dir / 'locks').glob('*')) if (self.dir / 'locks').exists() else [], [])

    def test_primary_uses_legacy_lock_so_old_and_new_scripts_exclude_each_other(self):
        locks = self.dir / 'locks'; (locks / 'segno-device.lock').mkdir(parents=True)
        holder = subprocess.Popen(['sleep', '60']); self.addCleanup(holder.wait); self.addCleanup(holder.kill)
        (locks / 'segno-device.lock' / 'pid').write_text(str(holder.pid))   # a live holder started by the old script
        for name in ('device', 'device:primary'):
            with self.subTest(lock=name), self.assertRaises(subprocess.TimeoutExpired):
                subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), name, 'echo', 'ran'], env=dict(os.environ, SEGNO_LOCK_DIR=str(locks)),
                               capture_output=True, text=True, timeout=4)
        # secondary is a different queue
        self.assertEqual(self.run_lock('device:secondary', 'echo', 'ran').stdout.strip(), 'ran')

    def hold(self, lockname):
        locks = self.dir / 'locks'; (locks / f'segno-{lockname}.lock').mkdir(parents=True, exist_ok=True)
        holder = subprocess.Popen(['sleep', '60']); self.addCleanup(holder.wait); self.addCleanup(holder.kill)
        (locks / f'segno-{lockname}.lock' / 'pid').write_text(str(holder.pid))

    def test_any_test_takes_the_first_configured_free_test_device(self):
        inner = 'echo "$SEGNO_DEVICE_TARGET $SEGNO_DEVICE_SERIAL"; ls ' + str(self.dir / 'locks')
        r = self.run_lock('device:any-test', 'bash', '-c', inner)
        self.assertEqual(r.stdout.split(), ['secondary', 'emulator-5560', 'segno-device-secondary.lock'], r.stderr)
        self.assertIn('using device role secondary', r.stderr)

    def test_any_test_moves_to_tertiary_then_primary_and_waits_when_all_are_busy(self):
        self.props.write_text(self.props.read_text() + f'segno.emu.tertiary={TERTIARY}/emulator-5562\n')
        self.hold('device-secondary')
        r = self.run_lock('device:any-test', 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET $SEGNO_DEVICE_SERIAL"', extra={'SEGNO_LOCK_POLL': '1'})
        self.assertEqual(r.stdout.split(), ['tertiary', 'emulator-5562'], r.stderr)
        self.hold('device-tertiary')
        r = self.run_lock('device:any-test', 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET $SEGNO_DEVICE_SERIAL"', extra={'SEGNO_LOCK_POLL': '1'})
        self.assertEqual(r.stdout.split(), ['primary', 'emulator-5556'], r.stderr)   # primary is a normal worker
        self.hold('device')
        with self.assertRaises(subprocess.TimeoutExpired):
            subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'device:any-test', 'echo', 'ran'],
                           env=dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1'), capture_output=True, timeout=4)

    def run_any(self, lock='device:any-test', extra=None):
        return self.run_lock(lock, 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET"', extra={'SEGNO_LOCK_POLL': '1', **(extra or {})})

    def test_any_test_rotates_least_recently_used_over_all_three_roles_including_primary(self):
        self.props.write_text(self.props.read_text() + f'segno.emu.tertiary={TERTIARY}/emulator-5562\n')
        picked = []
        for _ in range(7):
            r = self.run_any(); self.assertEqual(r.returncode, 0, r.stderr); picked.append(r.stdout.strip())
            time.sleep(1.05)   # marker granularity is one second
        self.assertEqual(picked, ['secondary', 'tertiary', 'primary', 'secondary', 'tertiary', 'primary', 'secondary'])

    def test_any_test_prefers_a_never_used_role_and_busy_roles_are_passed_over(self):
        self.props.write_text(self.props.read_text() + f'segno.emu.tertiary={TERTIARY}/emulator-5562\n')
        self.hold('device-secondary')
        self.assertEqual(self.run_any().stdout.strip(), 'tertiary')
        self.assertEqual(self.run_any().stdout.strip(), 'primary')   # tertiary was just used; primary never was

    def test_any_test_skips_an_unreachable_role_and_releases_its_lock(self):
        self.props.write_text(self.props.read_text() + f'segno.emu.tertiary={TERTIARY}/emulator-5562\n')
        r = self.run_any(extra={'FAKE_DOWN': 'emulator-5560'})
        self.assertEqual(r.stdout.strip(), 'tertiary', r.stderr)
        self.assertIn('skipping secondary', r.stderr)
        self.assertFalse(list((self.dir / 'locks').glob('segno-device-secondary.lock')))
        r = self.run_any(extra={'FAKE_DOWN': 'emulator-5560,emulator-5562'})
        self.assertEqual(r.stdout.strip(), 'primary', r.stderr)   # both test roles down: primary works

    def test_any_test_exits_69_when_every_candidate_is_down(self):
        r = self.run_any(extra={'FAKE_DOWN': 'emulator-5560,emulator-5556'})
        self.assertEqual((r.returncode, r.stdout), (69, ''), r.stderr)
        self.assertIn('no reachable device', r.stderr)

    def test_a_down_role_that_is_not_the_only_one_left_does_not_end_the_wait(self):
        self.hold('device')   # primary busy, secondary down: keep waiting (busy), do not exit 69
        with self.assertRaises(subprocess.TimeoutExpired):
            subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'device:any-test', 'echo', 'ran'],
                           env=dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1', FAKE_DOWN='emulator-5560'),
                           capture_output=True, timeout=4)

    def test_settings_test_skips_a_down_test_role_and_never_takes_primary(self):
        self.props.write_text(self.props.read_text() + f'segno.emu.tertiary={TERTIARY}/emulator-5562\n')
        r = self.run_any('device:settings-test', extra={'FAKE_DOWN': 'emulator-5560'})
        self.assertEqual(r.stdout.strip(), 'tertiary', r.stderr)
        r = self.run_any('device:settings-test', extra={'FAKE_DOWN': 'emulator-5560,emulator-5562,emulator-5556'})
        self.assertEqual(r.returncode, 69, r.stderr)

    def test_any_of_only_takes_the_listed_roles(self):
        self.props.write_text(self.props.read_text() + f'segno.emu.tertiary={TERTIARY}/emulator-5562\n')
        for _ in range(2):
            self.assertEqual(self.run_any('device:any-of:tertiary,primary').stdout.strip() in ('tertiary', 'primary'), True)
        self.assertEqual(self.run_any('device:any-of:tertiary').stdout.strip(), 'tertiary')
        for bad in ('device:any-of:', 'device:any-of:nope'):
            self.assertEqual(self.run_any(bad).returncode, 2, bad)

    def test_reachable_cli_exit_codes_and_probe_failure_is_a_distinct_exit(self):
        py = [sys.executable, '-I', str(ROOT / 'tools/common/devices.py'), 'reachable', 'secondary']
        run = lambda extra=None, path=None: subprocess.run(py, env=dict(os.environ, **(extra or {}), **({'PATH': path} if path else {})), capture_output=True, text=True)
        self.assertEqual(run().returncode, 0)
        self.assertEqual(run({'FAKE_DOWN': 'emulator-5560'}).returncode, 1)
        self.assertEqual(run(path='/nonexistent').returncode, 3)   # adb cannot be run at all
        nobin = self.dir / 'nobin'; nobin.mkdir(); (nobin / 'python3').symlink_to(sys.executable)
        r = self.run_any(extra={'PATH': f'{nobin}:/usr/bin:/bin'})   # a PATH without the fake adb: the probe fails to run, it is not "down"
        self.assertEqual((r.returncode, r.stdout), (70, ''), r.stderr)
        self.assertIn('probe failed to run', r.stderr)

    def waiting_auto(self, lock='device'):
        env = dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1')
        p = subprocess.Popen(['bash', str(ROOT / 'scripts/with-lock.sh'), lock, 'echo', 'auto-ran'], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        self.addCleanup(p.wait); self.addCleanup(p.kill)
        wanted = self.dir / 'locks' / 'segno-device-primary.wanted'
        for _ in range(100):
            if wanted.is_dir() and list(wanted.iterdir()): break
            time.sleep(0.1)
        return p, wanted

    def test_android_auto_waiter_blocks_any_test_from_taking_primary(self):
        self.hold('device')                       # an earlier test holds primary; the Auto test queues behind it
        p, wanted = self.waiting_auto()
        self.assertTrue(list(wanted.iterdir()), 'the waiter registers segno-device-primary.wanted')
        (self.dir / 'locks' / 'segno-device.lock' / 'pid').write_text('99999999')   # the holder dies: primary is free, the waiter not yet in
        for hold in ('device-secondary',):
            self.hold(hold)
        with self.assertRaises(subprocess.TimeoutExpired):   # secondary busy, primary free but wanted: any-test waits instead of starving Auto
            subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'device:any-test', 'echo', 'ran'],
                           env=dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='30'), capture_output=True, timeout=3)
        out, _ = p.communicate(timeout=60)           # the Auto waiter itself gets primary on its next poll
        self.assertEqual(out.strip(), 'auto-ran')
        self.assertFalse(wanted.exists())             # and unregisters

    def test_a_dead_android_auto_waiter_does_not_block_primary(self):
        wanted = self.dir / 'locks' / 'segno-device-primary.wanted'; wanted.mkdir(parents=True)
        dead = subprocess.Popen(['true']); dead.wait()
        (wanted / str(dead.pid)).write_text(str(dead.pid))
        self.hold('device-secondary')
        r = self.run_any()   # only primary is free; the stale marker is ignored (and dropped)
        self.assertEqual(r.stdout.strip(), 'primary', r.stderr)
        self.assertFalse((wanted / str(dead.pid)).exists())

    def test_any_of_also_respects_the_android_auto_waiter(self):
        wanted = self.dir / 'locks' / 'segno-device-primary.wanted'; wanted.mkdir(parents=True)
        live = subprocess.Popen(['sleep', '60']); self.addCleanup(live.wait); self.addCleanup(live.kill)
        (wanted / str(live.pid)).write_text(str(live.pid))
        with self.assertRaises(subprocess.TimeoutExpired):
            subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'device:any-of:primary', 'echo', 'ran'],
                           env=dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1'), capture_output=True, timeout=3)
        self.assertEqual(self.run_any('device:any-of:primary,secondary').stdout.strip(), 'secondary')

    def test_sigterm_while_waiting_cleans_up_the_waiter_marker(self):
        self.hold('device')
        p, wanted = self.waiting_auto()
        self.assertTrue(list(wanted.iterdir()))
        p.terminate(); p.wait(timeout=20)
        self.assertEqual(p.returncode, 143)
        self.assertFalse(wanted.exists())

    def test_android_auto_keeps_priority_through_primarys_own_lock(self):
        self.hold('device')
        with self.assertRaises(subprocess.TimeoutExpired):   # device:primary waits for the holder, it is not rerouted to another role
            subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'device:primary', 'echo', 'ran'],
                           env=dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1'), capture_output=True, timeout=3)

    def test_any_test_falls_back_to_primary_only_when_no_test_device_is_configured(self):
        self.props.write_text('')
        r = self.run_lock('device:any-test', 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET"; ls ' + str(self.dir / 'locks'))
        self.assertEqual(r.stdout.split(), ['primary', 'segno-device.lock'], r.stderr)

    def test_settings_test_never_uses_primary(self):
        self.hold('device-secondary')
        with self.assertRaises(subprocess.TimeoutExpired):   # waits for secondary instead of taking the free primary
            subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'device:settings-test', 'echo', 'ran'],
                           env=dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1'), capture_output=True, timeout=4)
        self.props.write_text('')
        r = self.run_lock('device:settings-test', 'echo', 'ran')
        self.assertEqual((r.returncode, r.stdout), (2, ''))
        self.assertIn('settings-test needs', r.stderr)

    def test_any_test_aborts_on_invalid_test_role_config_instead_of_using_primary(self):
        self.props.write_text('segno.emu.secondary=tcp:bad\n')
        r = self.run_lock('device:any-test', 'echo', 'ran')
        self.assertEqual((r.returncode, r.stdout), (2, ''))
        self.assertNotIn('primary', r.stderr.replace('refusing to resolve any role', ''))

    def test_any_test_with_one_explicit_server_and_one_bare_serial_role_runs_in_both_orders(self):
        for first, second in ((f'{REMOTE}/emulator-5560', 'emulator-5562'), ('emulator-5562', f'{REMOTE}/emulator-5560')):
            self.props.write_text(f'segno.emu.secondary={first}\nsegno.emu.tertiary={second}\n')
            r = self.run_lock('device:any-test', 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET $SEGNO_DEVICE_SERIAL ${ADB_SERVER_SOCKET:-none}"', lockdir=self.dir / f'locks-{first[:3]}')
            self.assertEqual(r.returncode, 0, r.stderr)
            role, serial, server = r.stdout.split()
            self.assertEqual(role, 'secondary')
            self.assertEqual(server, REMOTE if first.startswith('tcp') else OWN_SERVER)   # the frozen default, not the other role's server

    def test_stale_lock_recovery_never_lets_two_holders_in(self):
        locks = self.dir / 'locks'; stale = locks / 'segno-unit.lock'; stale.mkdir(parents=True)
        dead = subprocess.Popen(['true']); dead.wait()
        (stale / 'pid').write_text(str(dead.pid)); (stale / 'token').write_text('old')
        marker = self.dir / 'inside'; violations = self.dir / 'violations'; done = self.dir / 'done'
        section = (f'if mkdir {marker} 2>/dev/null; then sleep 0.3; rmdir {marker}; else echo x >> {violations}; fi; echo y >> {done}')
        env = dict(os.environ, SEGNO_LOCK_DIR=str(locks), SEGNO_LOCK_POLL='0.1')
        procs = [subprocess.Popen(['bash', str(ROOT / 'scripts/with-lock.sh'), 'unit', 'bash', '-c', section], env=env,
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) for _ in range(8)]
        for proc in procs:
            self.assertEqual(proc.wait(timeout=90), 0)
        self.assertFalse(violations.exists(), 'two holders were inside the critical section at once')
        self.assertEqual(len(done.read_text().split()), 8)
        self.assertEqual([p.name for p in locks.iterdir()], [])   # no lock, mutex or tombstone left behind

    def test_release_only_removes_a_lock_this_process_owns(self):
        locks = self.dir / 'locks'
        stolen = ('d=$SEGNO_LOCK_DIR/segno-unit.lock; echo someone-else > "$d/token"')   # another owner takes the directory over
        r = self.run_lock('unit', 'bash', '-c', stolen, lockdir=locks)
        self.assertEqual(r.returncode, 0)
        self.assertTrue((locks / 'segno-unit.lock').exists())   # not ours any more: left alone

    def test_unconfigured_tertiary_exits_2_with_a_clear_message(self):
        r = self.run_lock('device:tertiary', 'echo', 'ran')
        self.assertEqual((r.returncode, r.stdout), (2, ''))
        self.assertIn('tertiary is not configured', r.stderr)
        self.assertIn('segno.emu.tertiary', r.stderr)

    def test_unknown_and_unconfigured_targets_fail_without_running(self):
        r = self.run_lock('device:emulator-5556', 'echo', 'ran')
        self.assertEqual((r.returncode, r.stdout), (2, ''))
        self.assertIn('unknown device target', r.stderr)
        self.props.write_text('')
        r = self.run_lock('device:secondary', 'echo', 'ran')
        self.assertEqual((r.returncode, r.stdout), (2, ''))
        self.assertIn('not configured', r.stderr)
        r = self.run_lock('device:../x', 'echo', 'ran')
        self.assertEqual(r.returncode, 2)

    def test_stderr_never_prints_the_address(self):
        self.props.write_text(f'segno.emu.secondary={REMOTE}x/emulator-5560\n')
        r = self.run_lock('device:secondary', 'echo', 'ran')
        self.assertNotIn('203.0.113.7', r.stdout + r.stderr)
        self.assertNotEqual(r.returncode, 0)

    def test_primary_refuses_the_secondary_server_in_env(self):
        r = self.run_lock('device', 'echo', 'ran', extra={'ADB_SERVER_SOCKET': REMOTE})
        self.assertEqual((r.returncode, r.stdout), (2, ''))

    def test_gradle_and_generic_locks_unchanged_and_bad_dir_still_fails(self):
        locks = self.dir / 'locks'
        self.assertEqual(self.run_lock('gradle', 'bash', '-c', f'ls {locks}').stdout.split(), ['segno-gradle.lock'])
        self.assertEqual(self.run_lock('unit', 'bash', '-c', f'ls {locks}').stdout.split(), ['segno-unit.lock'])
        f = self.dir / 'file'; f.write_text('')
        self.assertNotEqual(self.run_lock('device:secondary', 'echo', 'x', lockdir=f).returncode, 0)


class QuaternaryRole(Env):
    """TS-2: the fourth role, a second test emulator on the tertiary's adb server. Configured only by segno.emu.quaternary /
    $SEGNO_EMU_QUATERNARY (no fallback), a test role for any-test and settings-test, skipped while unconfigured."""
    def write(self, text):
        self.props.write_text(f'segno.emu.secondary={REMOTE}/emulator-5560\nsegno.emu.tertiary={TERTIARY}/emulator-5560\n' + text)

    def lock(self, name, extra=None):
        env = dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1', **(extra or {}))
        return subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), name, 'bash', '-c', 'echo "$SEGNO_DEVICE_TARGET $SEGNO_DEVICE_SERIAL"'],
                              env=env, capture_output=True, text=True, timeout=60)

    def hold(self, lockname):
        locks = self.dir / 'locks'; (locks / f'segno-{lockname}.lock').mkdir(parents=True, exist_ok=True)
        holder = subprocess.Popen(['sleep', '60']); self.addCleanup(holder.wait); self.addCleanup(holder.kill)
        (locks / f'segno-{lockname}.lock' / 'pid').write_text(str(holder.pid))

    def test_configured_by_key_or_env_only_on_the_tertiary_server(self):
        self.write('')
        with self.assertRaises(devices.DeviceError) as e:
            devices.resolve('quaternary')
        self.assertIn('segno.emu.quaternary', str(e.exception)); self.assertIn('SEGNO_EMU_QUATERNARY', str(e.exception))
        self.write(f'segno.emu.quaternary={TERTIARY}/emulator-5562\n')
        t = devices.resolve('quaternary')
        self.assertEqual((t.name, t.serial, t.server), ('quaternary', 'emulator-5562', TERTIARY))
        self.assertEqual(devices.configured_test_roles(), ['secondary', 'tertiary', 'quaternary'])
        self.write('')
        with mock.patch.dict(os.environ, {'SEGNO_EMU_QUATERNARY': f'{TERTIARY}/emulator-5562'}):
            self.assertEqual(devices.resolve('quaternary').serial, 'emulator-5562')

    def test_unconfigured_is_skipped(self):
        self.write('')
        self.assertEqual(devices.configured_test_roles(), ['secondary', 'tertiary'])
        r = self.lock('device:quaternary')
        self.assertEqual((r.returncode, r.stdout), (2, ''))
        self.assertIn('quaternary is not configured', r.stderr)
        r = self.lock('device:settings-test', {'FAKE_DOWN': 'emulator-5560'})   # both configured test roles down, quaternary absent
        self.assertEqual(r.returncode, 69, r.stderr)                          # "all down", not a configuration error

    def test_invalid_configuration_aborts_everything(self):
        for value in ('nonsense/x', TERTIARY, f'{TERTIARY}/emulator-5560'):   # bad server, no serial, same device as tertiary
            with self.subTest(value=value):
                self.write(f'segno.emu.quaternary={value}\n')
                with self.assertRaises(devices.DeviceError) as e:
                    devices.resolve('secondary')
                self.assertNotIn('198.51.100.40', str(e.exception))
                for name in ('device:any-test', 'device:settings-test', 'device:secondary'):
                    r = self.lock(name)
                    self.assertEqual((r.returncode, r.stdout), (2, ''), name)
                    self.assertNotIn('198.51.100.40', r.stderr)

    def test_is_a_test_role_for_any_test_settings_test_and_any_of(self):
        self.write(f'segno.emu.quaternary={TERTIARY}/emulator-5562\n')
        self.hold('device-secondary'); self.hold('device-tertiary')
        self.assertEqual(self.lock('device:settings-test').stdout.split(), ['quaternary', 'emulator-5562'])
        self.assertEqual(self.lock('device:any-of:quaternary').stdout.split(), ['quaternary', 'emulator-5562'])
        self.hold('device-quaternary')
        self.assertEqual(self.lock('device:any-test').stdout.split(), ['primary', 'emulator-5556'])

    def test_never_primary_for_settings(self):
        self.write(f'segno.emu.quaternary={TERTIARY}/emulator-5562\n')
        r = self.lock('device:settings-test', {'FAKE_DOWN': 'emulator-5560,emulator-5562'})   # every test role down, primary up
        self.assertEqual((r.returncode, r.stdout), (69, ''), r.stderr)
        self.hold('device-secondary'); self.hold('device-tertiary'); self.hold('device-quaternary')
        with self.assertRaises(subprocess.TimeoutExpired):   # waits for a test role instead of taking the free primary
            subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'device:settings-test', 'echo', 'ran'],
                           env=dict(os.environ, SEGNO_LOCK_DIR=str(self.dir / 'locks'), SEGNO_LOCK_POLL='1'), capture_output=True, timeout=4)

    def test_settings_eligibility(self):
        import system_settings as ss
        self.write(f'segno.emu.quaternary={TERTIARY}/emulator-5562\n')
        t = devices.resolve('quaternary', allow_settings=True)
        self.assertIsNone(ss.refusal(t))
        self.assertIn('-e', ss.instrumentation_args(t)); self.assertIn('segnoAllowSystemSettings', ss.instrumentation_args(t))
        self.assertEqual(set(ss.TEST_ROLES), set(devices.TEST_ROLES))
        with self.assertRaises(devices.DeviceError):
            devices.resolve('primary', allow_settings=True)
        with mock.patch.dict(os.environ, {'SEGNO_DEVICE_TARGET': 'quaternary'}):
            self.assertEqual(apk_guard.device(system_settings=True).name, 'quaternary')

    def test_any_test_rotates_over_all_four_roles(self):
        self.props.write_text(f'segno.emu.secondary={REMOTE}/emulator-5560\nsegno.emu.tertiary={TERTIARY}/emulator-5560\n'
                              f'segno.emu.quaternary={TERTIARY}/emulator-5562\n')
        picked = []
        for _ in range(5):
            r = self.lock('device:any-test'); self.assertEqual(r.returncode, 0, r.stderr); picked.append(r.stdout.split()[0])
            time.sleep(1.05)   # marker granularity is one second
        self.assertEqual(picked, ['secondary', 'tertiary', 'quaternary', 'primary', 'secondary'])

    def test_shell_mirror_lists_the_same_roles(self):
        out = subprocess.run(['bash', '-c', f'. {ROOT}/scripts/lib/devices.sh; echo "$SEGNO_ROLES|$SEGNO_TEST_ROLES"'],
                             capture_output=True, text=True).stdout.strip()
        self.assertEqual(out, f'{" ".join(devices.ROLES)}|{" ".join(devices.TEST_ROLES)}')


if __name__ == '__main__':
    unittest.main()
