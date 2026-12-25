"""System-settings gate (docs/rules/devices.md; device roles): device tests and scripts never change system settings
(rotation, animation scales, locale, font scale, display size, airplane mode, Wi-Fi/mobile data ...) on a device the owner uses,
i.e. the `primary` role (the Android Auto emulator, default emulator-5556). Changes happen only on a test role (secondary/
tertiary, resolved with allow_settings), behind the record/restore gate; instrumentation tests are opt-in through
`-e segnoAllowSystemSettings true`, which runners pass for test roles only.

  - helper unit tests (tools/common/system_settings.py),
  - dry runs of every gated script with a fake adb (no device): refused before the first adb call on primary (and for a legacy
    runner), run and restore on a test role, phases that change nothing never write a setting,
  - static scans: any script spelling a settings change has the gate before it; androidTest files change settings only
    through SystemSettings.kt, whose every mutation goes through the gated `mutate`.
Run: python3 -m unittest discover -s tools/common/tests"""
import os, pathlib, re, sys, unittest
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import test_device_script_guard as dsg  # reuse its fake-adb sandbox (run_script)

REPO = dsg.REPO
sys.path.insert(0, str(REPO / 'tools' / 'common'))
import system_settings as ss
import devices

# What counts as changing a device-wide setting. Reads (`settings get`, `wm size` without a value) are fine.
PY_CHANGE = re.compile(r"""
    ['"]settings['"]\s*,\s*(?:['"]--user['"]\s*,\s*['"]?\w+['"]?\s*,\s*)?['"](?:put|delete|reset)['"]   # adb('shell','settings','put', ...)
  | \bsettings\s+(?:--user\s+\S+\s+)?(?:put|delete|reset)\b      # 'settings put global ...', 'settings --user 0 put ...'
  | --no-window-animation                                      # am instrument: animation scales to 0
  | airplane-mode['"]?[\s,]+['"]?(?:enable|disable)
  | \bsvc[\s'",]+(?:wifi|data|bluetooth|nfc|usb|power)\b
  | \bwm[\s'",]+(?:size|density|overscan)[\s'",]+(?:reset|\d)
  | \bcmd[\s'",]+(?:uimode|locale|bluetooth_manager|wifi)\b
  | \bsetprop\b | \buser_rotation\b | \baccelerometer_rotation\b | \bwindow_animation_scale\b | \btransition_animation_scale\b
""", re.X)
KT_CHANGE = re.compile(PY_CHANGE.pattern + r"""
  | \bUiDevice\b | \bset(?:Natural)?Orientation\w* | \bfreezeRotation\b | \bunfreezeRotation\b | \bsetRotation\b | \brotateLeft\b | \brotateRight\b
  | Settings\.(?:System|Global|Secure)\.put\w+ | \bsetApplicationLocales\b | \bsetDefaultNightMode\b | \bupdateConfiguration\b
""", re.X)
# Gate lines in scripts: module level (column 0), either a hard require or the recorded allow decision.
PY_GATE = re.compile(r'^(?:if [^\n]*: )?system_settings\.require_allowed\(')
SKIP_PARTS = {'tests', 'build', '__pycache__'}
# The gate itself and the adb policy (devices.py: settings shapes need a Target resolved with allow_settings, never on primary).
GATE_MODULES = {REPO / 'tools' / 'common' / name for name in ('system_settings.py', 'devices.py')}
KT_HELPER = REPO / 'app' / 'src' / 'androidTest' / 'kotlin' / 'io' / 'github' / 'segno_app' / 'android' / 'SystemSettings.kt'
KT_LEDGER = REPO / 'app' / 'src' / 'deviceTestShared' / 'kotlin' / 'io' / 'github' / 'segno_app' / 'android' / 'SettingsLedger.kt'   # the record/restore logic; its writes are injected


def scripts():
    for base in ('scripts', 'tools'):
        for f in sorted((REPO / base).rglob('*')):
            if f.suffix in ('.py', '.sh') and f.is_file() and not SKIP_PARTS & set(f.parts) and f not in GATE_MODULES:
                yield f


def code_lines(path):
    """(number, line) without comment-only lines."""
    for n, line in enumerate(path.read_text(errors='replace').splitlines(), 1):
        if not line.lstrip().startswith(('#', '//', '*', '/*')):
            yield n, line


def target(name, serial='emulator-5560', allow_settings=True):
    return devices.Target(name, serial, 'tcp:127.0.0.1:5037', allow_settings)


class HelperTest(unittest.TestCase):
    def test_primary_is_refused_even_resolved_for_settings(self):
        self.assertIn('never primary', ss.refusal(target('primary', 'emulator-5556')))
        self.assertIn('never primary', ss.refusal(target('primary', 'emulator-5562')))   # the role decides, not the serial
        with self.assertRaises(SystemExit) as e:
            ss.require_allowed(target('primary'), 'change the animator scale')
        self.assertIn('refusing to change the animator scale', str(e.exception))

    def test_a_legacy_runner_without_a_target_is_refused(self):
        self.assertIn('not migrated', ss.refusal(None))
        with self.assertRaises(SystemExit):
            ss.require_allowed(None, 'x')

    def test_the_protected_serial_is_refused_on_any_role(self):
        self.assertIn('Android Auto phone', ss.refusal(target('secondary', 'emulator-5556')))

    def test_a_target_not_resolved_for_settings_is_refused(self):
        self.assertIn('not resolved', ss.refusal(target('secondary', allow_settings=False)))

    def test_test_roles_are_allowed(self):
        for role in ('secondary', 'tertiary', 'quaternary'):
            self.assertIsNone(ss.refusal(target(role)))
            ss.require_allowed(target(role), 'x')

    def test_the_real_resolver_never_hands_primary_a_settings_target(self):
        with mock.patch.dict(os.environ, {'SEGNO_EMU_PRIMARY': 'emulator-5556', 'SEGNO_EMU_SECONDARY': 'tcp:127.0.0.1:5037/emulator-5560'}):
            with self.assertRaises(devices.DeviceError):
                devices.resolve('primary', allow_settings=True)
            self.assertIsNone(ss.refusal(devices.resolve('secondary', allow_settings=True)))

    def test_instrumentation_args_carry_the_flag_only_for_test_roles(self):
        self.assertEqual(['-e', 'segnoTargetRole', 'secondary', '-e', 'segnoTargetSerial', 'emulator-5560', '-e', 'segnoAllowSystemSettings', 'true'],
                         ss.instrumentation_args(target('secondary')))
        self.assertNotIn('segnoAllowSystemSettings', ss.instrumentation_args(target('primary', 'emulator-5556')))
        self.assertNotIn('segnoAllowSystemSettings', ss.instrumentation_args(target('secondary', 'emulator-5556')))
        # a test role the resolver did not authorise for settings gets no flag either (same decision as require_allowed)
        self.assertNotIn('segnoAllowSystemSettings', ss.instrumentation_args(target('secondary', allow_settings=False)))
        self.assertNotIn('segnoAllowSystemSettings', ss.instrumentation_args(target('secondary'), allow_flag=False))
        legacy = ss.instrumentation_args(None)
        self.assertEqual(['-e', 'segnoTargetRole', 'primary', '-e', 'segnoTargetSerial', 'emulator-5556'], legacy)

    def test_a_gated_skip_is_not_a_pass(self):
        skipped = ('INSTRUMENTATION_STATUS: stack=org.junit.AssumptionViolatedException: x: this test changes system settings\n'
                   'INSTRUMENTATION_STATUS_CODE: -4\n\nOK (2 tests)')
        with self.assertRaises(SystemExit):
            ss.assert_not_skipped(skipped)
        ss.assert_not_skipped('INSTRUMENTATION_STATUS_CODE: -4\nsome other assumption\nOK (1 test)')  # unrelated skips are not ours
        ss.assert_not_skipped('INSTRUMENTATION_STATUS_CODE: 0\nOK (2 tests)')


class FakeAdb:
    """dict-backed `settings` device for the host-side snapshot/restore: fail = command prefixes that do nothing."""
    def __init__(self, **values):
        self.values = {k.replace('__', '/'): v for k, v in values.items()}
        self.fail, self.calls = set(), []

    def __call__(self, *args):
        self.calls.append(args)
        out = ''
        cmd = ' '.join(args)
        if any(cmd.startswith(f) for f in self.fail):
            return mock.Mock(returncode=0, stdout='', stderr='')
        if args[:3] == ('shell', 'wm', 'size'):
            if len(args) == 4:
                self.values.pop('wm/size', None) if args[3] == 'reset' else self.values.__setitem__('wm/size', args[3])
            else:
                out = 'Physical size: 1080x2400' + (f"\nOverride size: {self.values['wm/size']}" if 'wm/size' in self.values else '')
        elif args[:3] == ('shell', 'settings', 'get'):
            out = self.values.get(f'{args[3]}/{args[4]}') or 'null'
        elif args[:3] == ('shell', 'settings', 'put'):
            self.values[f'{args[3]}/{args[4]}'] = args[5]
        elif args[:3] == ('shell', 'settings', 'delete'):
            self.values.pop(f'{args[3]}/{args[4]}', None)
        elif args[1:4] == ('cmd', 'connectivity', 'airplane-mode'):
            self.values['global/airplane_mode_on'] = '1' if args[4] == 'enable' else '0'
        elif args[1:3] == ('svc', 'wifi'):
            self.values['global/wifi_on'] = '1' if args[3] == 'enable' else '0'
        elif args[1:3] == ('svc', 'data'):
            self.values['global/mobile_data'] = '1' if args[3] == 'enable' else '0'
        return mock.Mock(returncode=0, stdout=out + '\n', stderr='')

    def writes(self):
        return [a for a in self.calls if a[:3] != ('shell', 'settings', 'get') and a != ('shell', 'wm', 'size')]


class HostSnapshotTest(unittest.TestCase):
    def settle(self):
        pass

    def test_unchanged_settings_are_not_touched(self):
        adb = FakeAdb(global__animator_duration_scale='1.0', system__font_scale='1.3', global__airplane_mode_on='0')
        snap = ss.snapshot(adb)
        self.assertEqual([], ss.restore_differences(adb, snap, settle=self.settle))
        self.assertEqual([], adb.writes())

    def test_changed_and_stranded_settings_are_put_back_and_absent_ones_deleted(self):
        adb = FakeAdb(global__animator_duration_scale='1.0', system__font_scale='1.3', global__airplane_mode_on='1', global__wifi_on='0')
        snap = ss.snapshot(adb)
        adb.values.update({'global/animator_duration_scale': '0', 'system/font_scale': '2.0', 'global/airplane_mode_on': '0',
                           'global/wifi_on': '1', 'global/window_animation_scale': '0', 'global/mobile_data': '0'})   # last two were absent
        self.assertEqual([], ss.restore_differences(adb, snap, settle=self.settle))
        self.assertEqual('1.0', adb.values['global/animator_duration_scale'])
        self.assertEqual('1.3', adb.values['system/font_scale'])
        self.assertEqual('1', adb.values['global/airplane_mode_on'])      # enable, through the airplane command
        self.assertEqual('0', adb.values['global/wifi_on'])
        self.assertNotIn('global/window_animation_scale', adb.values)     # absent stays absent
        self.assertNotIn('global/mobile_data', adb.values)

    def test_a_restore_that_does_nothing_is_reported_and_the_rest_still_restored(self):
        adb = FakeAdb(global__animator_duration_scale='1.0', system__font_scale='1.3')
        snap = ss.snapshot(adb)
        adb.values.update({'global/animator_duration_scale': '0', 'system/font_scale': '2.0'})
        adb.fail.add('shell settings put global animator_duration_scale')
        problems = ss.restore_differences(adb, snap, settle=self.settle)
        self.assertEqual(1, len(problems), problems)
        self.assertIn('animator_duration_scale', problems[0])
        self.assertEqual('1.3', adb.values['system/font_scale'])

    def test_a_changed_display_size_is_reset_or_put_back(self):
        adb = FakeAdb()
        snap = ss.snapshot(adb)
        adb.values['wm/size'] = '1080x1920'   # the run left an override behind; there was none before
        self.assertEqual([], ss.restore_differences(adb, snap, settle=self.settle))
        self.assertNotIn('wm/size', adb.values)
        self.assertIn(('shell', 'wm', 'size', 'reset'), adb.calls)
        adb = FakeAdb(wm__size='900x1600')
        snap = ss.snapshot(adb)
        adb.values['wm/size'] = '1080x1920'
        self.assertEqual([], ss.restore_differences(adb, snap, settle=self.settle))
        self.assertEqual('900x1600', adb.values['wm/size'])

    def test_an_unreadable_display_size_is_never_taken_for_no_override(self):
        for bad in ('', 'Exception occurred', 'Physical size: 1080x2400\nOverride size: oops', 'Override size: 900x1600',
                    'Physical size: 1080x2400\nsomething else'):
            adb = FakeAdb(wm__size='900x1600')
            real = adb.__call__
            def flaky(*args, _bad=bad, _real=real):
                if args == ('shell', 'wm', 'size'):
                    return mock.Mock(returncode=0, stdout=_bad + '\n', stderr='')
                return _real(*args)
            snap = ss.snapshot(flaky)
            with self.subTest(output=bad):
                self.assertNotIn(('wm', 'size', 'display'), snap)          # unreadable: not snapshotted
                adb.values['wm/size'] = '1080x1920'                          # a run changed it; restore must not reset it
                self.assertEqual([], ss.restore_differences(adb, snap, settle=self.settle))
                self.assertNotIn(('shell', 'wm', 'size', 'reset'), adb.calls)
                self.assertEqual('1080x1920', adb.values['wm/size'])

    def test_unreadable_keys_are_skipped(self):
        def adb(*args):
            return mock.Mock(returncode=0, stdout='Exception occurred while executing\n', stderr='')
        self.assertEqual({}, ss.snapshot(adb))


class InterruptedRunTest(unittest.TestCase):
    """run_instrumentation.py --system-settings restores the snapshotted settings before it uninstalls, also when the run is
    killed (SIGTERM) in the middle of the instrumentation, as after a host timeout. Stateful fake adb, no device."""
    ARGV = ['--pkg', 'io.github.segno_app.android.dl1', '--class', 'Bat6DeepSleepDeviceTest', '--system-settings']
    BODY = ('''#!/bin/sh
echo "$@" >> "LOG"
D="LOG.state"; mkdir -p "$D"
shift 2
case "$1 $2 $3" in
  "shell settings get") if [ -f "$D/$4_$5" ]; then cat "$D/$4_$5"; else echo null; fi; exit 0;;
  "shell settings put") echo "$6" > "$D/$4_$5"; exit 0;;
  "shell settings delete") rm -f "$D/$4_$5"; exit 0;;
esac
case "$*" in
  get-state*) echo device;;
  *"am instrument"*) echo 0 > "$D/global_animator_duration_scale"; echo 2.0 > "$D/system_font_scale"; echo "settings changed" >> "LOG"; sleep 30;;
esac
exit 0
''')

    def run_interrupted(self, state, role='secondary'):
        return dsg.DeviceScriptGuardTest.run_script(None, 'tools/common/run_instrumentation.py', self.ARGV, apks='stubbed', timeout=40,
                                                    env={'SEGNO_DEVICE_TARGET': role}, adb_body=self.BODY, interrupt_when='settings changed', state=state)

    def test_sigterm_during_the_instrumentation_restores_before_uninstalling(self):
        r, calls, files = self.run_interrupted({'global_animator_duration_scale': '1.0'})   # font_scale was absent
        lines = calls.splitlines()
        self.assertEqual('1.0', files.get('global_animator_duration_scale'), f'{calls!r} {r.stderr[-400:]!r}')
        self.assertNotIn('system_font_scale', files, 'an originally absent key is deleted again')
        restore = max(i for i, l in enumerate(lines) if 'settings put global animator_duration_scale 1.0' in l)
        first_uninstall = next(i for i, l in enumerate(lines) if ' uninstall ' in f' {l} ')
        self.assertLess(restore, first_uninstall, 'settings are restored before anything is uninstalled')
        self.assertGreater(restore, next(i for i, l in enumerate(lines) if 'am instrument' in l))
        self.assertNotEqual(0, r.returncode)

    def test_a_run_that_changed_nothing_writes_nothing(self):
        body = self.BODY.replace('echo 0 > "$D/global_animator_duration_scale"; echo 2.0 > "$D/system_font_scale"; ', '')
        r, calls, files = dsg.DeviceScriptGuardTest.run_script(None, 'tools/common/run_instrumentation.py', self.ARGV, apks='stubbed', timeout=40,
                                                               env={'SEGNO_DEVICE_TARGET': 'secondary'}, adb_body=body, interrupt_when='am instrument',
                                                               state={'global_animator_duration_scale': '1.0'})
        self.assertNotRegex(calls, r'settings (put|delete)')

    def test_primary_cannot_run_with_system_settings(self):
        r, calls, _ = dsg.DeviceScriptGuardTest.run_script(None, 'tools/common/run_instrumentation.py', self.ARGV, apks='stubbed', timeout=40,
                                                           env={'SEGNO_DEVICE_TARGET': 'primary'}, adb_body=self.BODY)
        self.assertNotEqual(0, r.returncode)
        self.assertIn('refusing', r.stderr)
        self.assertEqual('', calls)



class GatedScriptsTest(unittest.TestCase):
    """Dry runs with a fake adb (the sandbox of test_device_script_guard; SEGNO_DEVICE_TARGET names the role)."""
    # script, argv, extra env: the runs that change a setting (none since PF-1: the font-scale runs were removed)
    CHANGING = []
    # the other gated scripts (the change happens in the instrumentation, a device-state command or after the shared gate):
    # script, argv, extra env, roles that must be refused before the first adb call ('' = no lock target)
    GATED = []   # no standalone settings-changing runner left
    # every script with a module-level system_settings gate: the dry runs above and below, plus the instrumentation runner
    # (InterruptedRunTest)
    ALL_GATED = ({rel for rel, *_ in CHANGING} | {rel for rel, *_ in GATED} | {'tools/common/run_instrumentation.py'})
    # the same scripts in the phases that change nothing
    READ_ONLY = [('tools/fx-3/device-check.py', ['player'], {}),
                 ('tools/fx-3/device-check.py', ['before'], {}), ('tools/fx-3/device-check.py', ['after'], {})]
    WRITES = re.compile(r'\bsettings (?:put|delete)\b|airplane-mode (?:enable|disable)|\bsvc \w+ (?:enable|disable)')

    def run_script(self, rel, argv, env):
        return dsg.DeviceScriptGuardTest.run_script(None, rel, argv, apks='stubbed', env=env, timeout=30)

    def assert_refused(self, rel, argv, env, why):
        r, calls, _ = self.run_script(rel, argv, env)
        msg = f'{rel} {argv} [{why}]: rc={r.returncode} calls={calls!r} stderr={r.stderr[-500:]!r}'
        self.assertNotEqual(0, r.returncode, msg)
        self.assertRegex(r.stderr, r'(?:apk_guard|system_settings): refusing', msg)
        self.assertEqual('', calls, msg)  # before the first adb call: nothing installed, nothing changed
        self.assertNotIn('Traceback', r.stderr, msg)

    def test_changing_runs_are_refused_on_primary(self):
        for rel, argv, extra in self.CHANGING:
            for role in ('primary', ''):   # '' = no lock target
                with self.subTest(script=rel, role=role):
                    self.assert_refused(rel, argv, {**extra, 'SEGNO_DEVICE_TARGET': role}, f'role {role!r}')

    def test_the_other_gated_scripts_are_refused_on_primary(self):
        for rel, argv, extra, roles in self.GATED:
            for role in roles:
                with self.subTest(script=rel, role=role):
                    self.assert_refused(rel, argv, {**extra, 'SEGNO_DEVICE_TARGET': role}, f'role {role!r}')

    def test_gated_scripts_use_the_gate(self):
        for rel in sorted(self.ALL_GATED):
            text = (REPO / rel).read_text()
            with self.subTest(script=rel):
                self.assertTrue(re.search(r'apk_guard\.(?:verify\w*|device)\(', text) and re.search(r'\bsystem_settings=(?!False\b)\S', text),
                                f'{rel}: get the device with apk_guard.verify*/device(..., system_settings=True)')
                self.assertTrue(any(PY_GATE.match(l) for _, l in code_lines(REPO / rel)),
                                f'{rel}: system_settings.require_allowed(TARGET, what) at module level')

    def test_every_script_with_a_gate_is_listed_here(self):
        gated = {str(f.relative_to(REPO)) for f in scripts() if any(PY_GATE.match(l) for _, l in code_lines(f))}
        self.assertEqual(set(), gated - self.ALL_GATED,
                         'a new gated script: add a dry run to CHANGING or GATED (and document how it runs in its docstring)')

    def test_changing_runs_work_on_a_test_role_and_restore(self):
        for rel, argv, extra in self.CHANGING:
            with self.subTest(script=rel):
                r, calls, _ = self.run_script(rel, argv, {**extra, 'SEGNO_DEVICE_TARGET': 'secondary'})
                self.assertNotRegex(r.stderr, r'(?:apk_guard|system_settings): refusing', r.stderr[-500:])
                lines = calls.splitlines()
                self.assertTrue(any('settings put' in l for l in lines), calls)
                self.assertTrue(all(l.startswith('-s emulator-5560 ') for l in lines if l), f'only the secondary device is used: {calls!r}')
                first_put = next(i for i, l in enumerate(lines) if 'settings put' in l)
                self.assertTrue(any('settings put' in l or 'settings delete' in l for l in lines[first_put + 1:]),
                                f'the old value is put back after the change: {calls!r}')

    def test_phases_that_change_nothing_never_write_a_setting_and_still_run_on_primary(self):
        for rel, argv, extra in self.READ_ONLY:
            with self.subTest(script=rel, argv=argv):
                r, calls, _ = self.run_script(rel, argv, {**extra, 'SEGNO_DEVICE_TARGET': 'primary'})
                self.assertNotRegex(r.stderr, r'(?:apk_guard|system_settings): refusing', r.stderr[-500:])
                self.assertNotRegex(calls, self.WRITES)
                self.assertIn('install', calls)

    def test_fx3_baseline_phases_stop_instead_of_resetting_a_changed_font_scale(self):
        src = (REPO / 'tools/fx-3/device-check.py').read_text()  # read-only check; the dry-run fake adb always answers empty
        self.assertIn("old_scale not in ('', 'null', '1.0', '1')", src)
        self.assertNotIn("'font_scale', '1.0'", src)


class StaticScanTest(unittest.TestCase):
    def test_every_script_that_changes_settings_has_the_gate_first(self):
        found = []
        for f in scripts():
            lines = list(code_lines(f))
            first = next((n for n, l in lines if PY_CHANGE.search(l)), None)
            if first is None:
                continue
            found.append(str(f.relative_to(REPO)))
            rel = f.relative_to(REPO)
            if f.suffix == '.sh':
                gate = next((n for n, l in lines if 'SEGNO_ALLOW_SYSTEM_SETTINGS' in l and 'emulator-5556' in f.read_text()), None)
            else:
                gate = next((n for n, l in lines if PY_GATE.match(l)), None)
            with self.subTest(script=str(rel)):
                self.assertIsNotNone(gate, f'{rel}:{first} changes a system setting without a system_settings gate at module level')
                self.assertLess(gate, first, f'{rel}: the gate (line {gate}) must come before the first settings change (line {first})')
                text = f.read_text()
                if f.suffix == '.py':
                    self.assertRegex(text, r'import [^\n]*system_settings', f'{rel} does not import system_settings')
        # No script changes a setting itself since PF-1; the patterns must still match the shapes they guard against, or a
        # regex regression would make the scan vacuous.
        for shape in ("adb('shell', 'settings', 'put', 'system', 'font_scale', '2.0')", "adb shell settings put global animator_duration_scale 0"):
            self.assertRegex(shape, PY_CHANGE)

    def test_every_gated_kotlin_class_is_run_with_the_flag_by_a_script(self):
        """A class that calls SystemSettings.assumeAllowed would otherwise skip forever; at least it must be a known one."""
        users = {f.stem for f in (REPO / 'app/src/androidTest').rglob('*.kt') if f != KT_HELPER and 'SystemSettings.' in f.read_text()}
        self.assertEqual({'Ca2DeviceTest', 'OfflineRecoveryDeviceTest', 'ConnectHandoverDeviceTest', 'ConnectOfflineDeviceTest'}, users,
                         'a new test that changes settings: list it here and document how it is run in its runner\'s docstring')

    def test_android_tests_change_settings_only_through_SystemSettings(self):
        offenders = []
        for f in sorted((REPO / 'app/src/androidTest').rglob('*.kt')) + sorted((REPO / 'app/src/debug').rglob('*.kt')) + sorted((REPO / 'app/src/deviceTestShared').rglob('*.kt')):
            if f in (KT_HELPER, KT_LEDGER):
                continue
            for n, line in code_lines(f):
                if KT_CHANGE.search(line):
                    offenders.append(f'{f.relative_to(REPO)}:{n}: {line.strip()}')
        self.assertEqual([], offenders, 'device tests change system settings only via SystemSettings (opt-in, never on emulator-5556)')

    def test_every_mutation_in_the_helper_goes_through_the_gate(self):
        text = KT_HELPER.read_text()
        self.assertRegex(text, r'private fun mutate\(command: String\): String \{\s*val reason = refusal\(\)\s*check\(reason == null\)')
        self.assertIn('SettingsLedger(read = ::shell, write = ::mutate)', text)   # the ledger can only write through the gate
        self.assertIn('"emulator-5556"', text)
        self.assertIn('"primary"', text)
        self.assertIn('testRoles', text)   # no test role named -> no change, whatever the flag
        for n, line in code_lines(KT_HELPER):
            self.assertNotRegex(line, r'settings (?:put|delete)|airplane-mode|\bsvc ', f'SystemSettings.kt:{n} spells a change itself: {line.strip()}')
        self.assertEqual(1, len(re.findall(r'executeShellCommand', text)), 'one shell entry point')
        ledger = KT_LEDGER.read_text()
        self.assertEqual(0, len(re.findall(r'executeShellCommand|Runtime\.getRuntime|ProcessBuilder', ledger)), 'the ledger has no shell of its own')

    def test_scan_patterns_catch_the_known_spellings(self):
        for sample in ("shell('settings put global animator_duration_scale 0')", "adb('shell','settings','put','global','x','0')",
                       "adb('shell','settings','delete','system','font_scale')", "'cmd connectivity airplane-mode enable'",
                       "adb('shell', 'cmd', 'connectivity', 'airplane-mode', 'disable')", 'shell("svc wifi disable")',
                       "adb('shell','wm','size','1080x1920')", "adb('shell','wm','density','reset')", "'setprop persist.x 1'",
                       "adb('shell','settings','put','system','user_rotation','1')", "adb('shell','settings','reset','global','x')",
                       "adb('shell','settings','--user','0','put','system','font_scale','2')", "'settings --user current put secure x 1'",
                       "adb('shell','am','instrument','-w','--no-window-animation','p/r')"):
            self.assertTrue(PY_CHANGE.search(sample), sample)
        for sample in ('UiDevice.getInstance(i).freezeRotation()', 'uiDevice.unfreezeRotation()', 'device.setOrientationLeft()',
                       'Settings.System.putInt(r, "x", 1)', 'device.rotateLeft()', 'device.setOrientation(0)', 'shell("settings reset global x")'):
            self.assertTrue(KT_CHANGE.search(sample), sample)
        for sample in ("adb('shell','settings','get','global','animator_duration_scale')", "adb('shell','wm','size')",
                       'wm size; wm density', "adb('shell','cmd','statusbar','collapse')"):
            self.assertFalse(PY_CHANGE.search(sample), sample)


if __name__ == '__main__':
    unittest.main()
