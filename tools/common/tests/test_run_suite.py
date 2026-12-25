"""run_suite.py builds its class list and the settings-gated set from the androidTest sources (no device involved)."""
import pathlib, sys, unittest, unittest.mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
import run_suite


class RunSuiteDiscoveryTest(unittest.TestCase):
    def test_android_auto_classes_are_excluded_and_subpackages_use_the_fqn(self):
        classes, _ = run_suite.discover()
        self.assertFalse([c for c in classes if run_suite.EXCLUDED.match(c.rsplit('.', 1)[-1])])
        self.assertIn('Bat6DeepSleepDeviceTest', classes)
        # A class in a subpackage is listed by its FQN.
        self.assertTrue(all('.' not in c or c.startswith('io.github.segno_app.android.') for c in classes))
        # REL-100: BAT-7's media-button test needs a qaAuto build, so it runs in the qaAuto pass, not here; other names stay in.
        self.assertNotIn('Bat7ServiceStopDeviceTest', classes)
        self.assertIsNone(run_suite.EXCLUDED.match('Bat7ServiceStopDeviceTestHelper'))
        self.assertIsNone(run_suite.EXCLUDED.match('Bat7OtherDeviceTest'))
        self.assertEqual(len(classes), len(set(classes)))
        # A helper that only mentions @Test in a comment is no test class (SegnoQaState's KDoc names `@Test(timeout)`).
        self.assertNotIn('SegnoQaState', classes)
        self.assertIsNone(run_suite.TEST_ANNOTATION.search('/** keep `@Test(timeout)` short */\nclass Helper'))
        self.assertIsNotNone(run_suite.TEST_ANNOTATION.search('class T {\n    @Test(timeout = 1) fun t() {}\n}'))

    def test_gated_set_is_the_settings_users(self):
        classes, gated = run_suite.discover()
        self.assertEqual({'Ca2DeviceTest', 'OfflineRecoveryDeviceTest', 'ConnectHandoverDeviceTest', 'ConnectOfflineDeviceTest'}, gated)
        self.assertTrue(gated <= set(classes))

    def test_qa_classes_are_those_that_log_in_to_the_real_qa_server(self):
        classes, _ = run_suite.discover()
        qa = run_suite.discover_qa()
        self.assertIn('Gp1QaGaplessDeviceTest', qa)
        self.assertTrue(qa <= set(classes))
        self.assertFalse([c for c in qa if run_suite.EXCLUDED.match(c)])   # Aa2* is an Auto class
        self.assertNotIn('Bat6DeepSleepDeviceTest', qa)

    def test_lock_routing(self):
        gated, qa = {'GatedTest', 'GatedQaTest'}, {'QaTest', 'GatedQaTest'}
        f = lambda c, roles: run_suite.lock_for(c, gated, qa, roles)
        self.assertEqual(f('PlainTest', []), ('device:any-test', False))
        self.assertEqual(f('GatedTest', ['primary']), ('device:settings-test', False))
        self.assertEqual(f('QaTest', ['tertiary', 'primary']), ('device:any-of:tertiary,primary', False))
        self.assertEqual(f('GatedQaTest', ['tertiary', 'primary']), ('device:any-of:tertiary', False))   # never primary for settings
        self.assertEqual(f('GatedQaTest', ['primary']), ('device:settings-test', True))
        self.assertEqual(f('QaTest', []), ('device:any-test', True))   # runs anyway, reported as skipped
        self.assertEqual(f('Ca3NearFullDeviceTest', ['primary']), ('device:secondary', False))   # fills the disk: secondary only

    def test_settings_classes_stay_on_roles_the_device_side_accepts(self):
        self.assertEqual(run_suite.device_settings_roles()[:2], ['secondary', 'tertiary'])
        self.assertEqual(run_suite.settings_lock(['secondary', 'tertiary'], ['secondary', 'tertiary']), 'device:settings-test')
        self.assertEqual(run_suite.settings_lock(['secondary', 'tertiary', 'quaternary'], ['secondary', 'tertiary', 'quaternary']), 'device:settings-test')
        self.assertEqual(run_suite.settings_lock(['secondary', 'tertiary', 'quaternary'], ['secondary', 'tertiary']), 'device:any-of:secondary,tertiary')
        self.assertIsNone(run_suite.settings_lock(['quaternary'], ['secondary', 'tertiary']))
        gated, qa = {'GatedQaTest'}, {'GatedQaTest'}
        self.assertEqual(run_suite.lock_for('GatedQaTest', gated, qa, ['quaternary', 'tertiary', 'primary'], 'device:any-of:secondary,tertiary',
                                            ['secondary', 'tertiary']), ('device:any-of:tertiary', False))
        self.assertEqual(run_suite.lock_for('GatedQaTest', gated, set(), [], 'device:any-of:secondary,tertiary'),
                         ('device:any-of:secondary,tertiary', False))

    def test_probe_asks_each_configured_role_once_and_prints_nothing(self):
        import io, contextlib
        def resolve(role):
            if role in ('secondary', 'quaternary'): raise run_suite.devices.DeviceError('not configured')
        asked = []
        answers = {'primary': 'no', 'tertiary': 'yes'}
        def probe(role): asked.append(role); return answers[role]
        buf = io.StringIO()
        with unittest.mock.patch.object(run_suite.devices, 'qa_endpoint', return_value=('qa.invalid', 4533)), \
             unittest.mock.patch.object(run_suite.devices, 'resolve', resolve), contextlib.redirect_stdout(buf):
            self.assertEqual(run_suite.probe_qa_roles(probe), (['tertiary'], True, []))
            answers['primary'] = 'unknown'
            self.assertEqual(run_suite.probe_qa_roles(probe), (['tertiary'], True, ['primary']))
        self.assertEqual(asked, ['primary', 'tertiary', 'primary', 'tertiary'])   # secondary and quaternary are unconfigured: not probed
        self.assertEqual(buf.getvalue(), '')
        with unittest.mock.patch.object(run_suite.devices, 'qa_endpoint', return_value=None):
            self.assertEqual(run_suite.probe_qa_roles(probe), ([], False, []))

    def test_only_a_pass_is_relabelled_skip_a_failure_stays_a_failure(self):
        ok, fail = 'OK (3 tests)', 'Tests run: 3,  Failures: 1'
        self.assertEqual(run_suite.result_of(ok, 0, True), run_suite.SKIP_QA)
        self.assertEqual(run_suite.result_of(ok, 0, False), 'OK 3')
        self.assertEqual(run_suite.result_of(fail, 1, True), 'FAIL 1/3')
        self.assertEqual(run_suite.result_of('boom', 1, True), 'ERROR rc=1')

    def test_probe_role_locked_maps_exit_codes_and_retries_a_busy_lock(self):
        rcs = iter([75, 75, 0])
        with unittest.mock.patch.object(run_suite.subprocess, 'run', lambda *a, **k: unittest.mock.Mock(returncode=next(rcs))):
            self.assertEqual(run_suite.probe_role_locked('tertiary', wait=0), 'yes')
        for rc, want in ((1, 'no'), (2, 'none'), (3, 'unknown'), (4, 'down'), (9, 'unknown')):
            with unittest.mock.patch.object(run_suite.subprocess, 'run', lambda *a, **k: unittest.mock.Mock(returncode=rc)):
                self.assertEqual(run_suite.probe_role_locked('x', wait=0), want)
        with unittest.mock.patch.object(run_suite.subprocess, 'run', lambda *a, **k: unittest.mock.Mock(returncode=75)):
            self.assertEqual(run_suite.probe_role_locked('x', attempts=2, wait=0), 'unknown')   # stays busy: unknown, not "no"

    def test_default_workers_is_one_per_configured_role(self):
        with unittest.mock.patch.object(run_suite.devices, 'configured_test_roles', return_value=['secondary', 'tertiary']):
            self.assertEqual(run_suite.configured_role_count(), 3)   # quaternary unconfigured: skipped
        with unittest.mock.patch.object(run_suite.devices, 'configured_test_roles', return_value=['secondary', 'tertiary', 'quaternary']):
            self.assertEqual(run_suite.configured_role_count(), 4)
        def invalid(): raise run_suite.devices.DeviceError('quaternary: not a valid adb serial')
        with unittest.mock.patch.object(run_suite.devices, 'configured_test_roles', invalid), self.assertRaises(SystemExit):
            run_suite.configured_role_count()

    def test_qa_probe_covers_the_fourth_role(self):
        asked = []
        with unittest.mock.patch.object(run_suite.devices, 'qa_endpoint', return_value=('qa.invalid', 4533)), \
             unittest.mock.patch.object(run_suite.devices, 'resolve', lambda role: None):
            run_suite.probe_qa_roles(lambda role: asked.append(role) or 'yes')
        self.assertIn('quaternary', asked)

    def test_script_never_names_a_device_mutation(self):
        text = (pathlib.Path(run_suite.__file__)).read_text()
        self.assertNotIn('adb', text.replace('run_instrumentation', ''))


KT_MAIN = """package io.github.segno_app.android.queue

import x.y

@Immutable
data class QueueWidget(val id: String)
internal fun <T> List<T>.reorderWidgets(): List<T> = this
private fun hiddenHelper() = 1
val icon = 1
fun SegnoAppLike() = Unit
class Hubbable
"""


class PreviewSelectionTest(unittest.TestCase):
    def setUp(self):
        import tempfile
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        tests = self.root / run_suite.ANDROID_TEST / 'kotlin/io/github/segno_app/android'; tests.mkdir(parents=True)
        main = self.root / 'app/src/main/kotlin/io/github/segno_app/android/queue'; main.mkdir(parents=True)
        (main / 'QueueWidget.kt').write_text(KT_MAIN)
        (self.root / 'core/src/test/kotlin').mkdir(parents=True); (self.root / 'core/src/test/kotlin/X.kt').write_text('class QueueWidgetFake')
        def cls(name, body): (tests / f'{name}.kt').write_text(f'package io.github.segno_app.android\nclass {name} {{\n    @Test fun t() {{ {body} }}\n}}\n')
        cls('CoreTest', '')
        cls('ChangedTest', '')
        cls('UsesWidgetTest', 'QueueWidget("a")')
        cls('UsesExtensionTest', 'listOf(1).reorderWidgets()')
        cls('UsesPrivateTest', 'hiddenHelper(); icon')
        cls('QaTest', 'SegnoQa.signIn(app.sessions)')
        cls('Aa2AutoTest', 'QueueWidget("a")')   # Android Auto: never selected
        for i in range(10):   # Hubbable is named by 10 of 17 classes: a hub
            cls(f'Hub{i}Test', 'Hubbable()')
        self.core = self.root / 'tools/common/suite-core.txt'; self.core.parent.mkdir(parents=True)
        self.core.write_text('# comment\nCoreTest   # trailing comment\n\n')

    def select(self, files):
        return run_suite.preview_selection('base', root=self.root, files=files, core_file=self.core)

    def test_top_level_names_skip_private_and_members(self):
        self.assertEqual(run_suite.top_level_names(KT_MAIN), {'QueueWidget', 'reorderWidgets', 'icon', 'SegnoAppLike', 'Hubbable'})

    def test_union_of_core_changed_and_covers_with_reasons(self):
        sel = self.select([f'{run_suite.ANDROID_TEST}/kotlin/io/github/segno_app/android/ChangedTest.kt',
                           'app/src/main/kotlin/io/github/segno_app/android/queue/QueueWidget.kt', 'core/src/test/kotlin/X.kt', 'README.md'])
        self.assertEqual(sel['CoreTest'], ['core'])
        self.assertEqual(sel['QaTest'], ['core'])          # every real-server class is core
        self.assertEqual(sel['ChangedTest'], ['changed'])
        self.assertEqual(sel['UsesWidgetTest'], ['covers QueueWidget.kt'])
        self.assertEqual(sel['UsesExtensionTest'], ['covers QueueWidget.kt'])   # extension function by name
        self.assertNotIn('UsesPrivateTest', sel)            # private and short (< 5 chars) names select nothing
        self.assertFalse([c for c in sel if c.startswith('Hub')])   # hub declaration: left to the core set
        self.assertNotIn('Aa2AutoTest', sel)

    def test_test_sources_select_nothing_and_no_change_is_core_only(self):
        self.assertEqual(set(self.select(['core/src/test/kotlin/X.kt'])), {'CoreTest', 'QaTest'})
        self.assertEqual(set(self.select([])), {'CoreTest', 'QaTest'})

    def test_unknown_core_name_fails_loudly(self):
        self.core.write_text('CoreTest\nNoSuchDeviceTest\n')
        with self.assertRaises(SystemExit) as e:
            self.select([])
        self.assertIn('NoSuchDeviceTest', str(e.exception))

    def test_checked_in_core_file_names_only_known_classes(self):
        classes, _ = run_suite.discover()
        core = run_suite.read_core(classes)
        self.assertIn('PlaybackDeviceTest', core); self.assertIn('SessionDeviceTest', core)

    def test_unknown_only_class_exits_2(self):
        with self.assertRaises(SystemExit) as e, unittest.mock.patch('sys.stderr'):
            run_suite.main(['--pkg', 'io.github.segno_app.android.ts2c', '--only', 'NoSuchClassXyz'])
        self.assertEqual(e.exception.code, 2)

    def test_bad_base_ref_fails_loudly(self):
        with self.assertRaises(SystemExit):
            run_suite.changed_files('no-such-ref-ts2', root=run_suite.ROOT)

    def test_list_runs_nothing(self):
        import io, contextlib
        buf = io.StringIO()
        with unittest.mock.patch.object(run_suite.subprocess, 'run', side_effect=AssertionError('nothing may run')) as _r, \
             unittest.mock.patch.object(run_suite, 'changed_files', return_value=[]), contextlib.redirect_stdout(buf):
            self.assertEqual(run_suite.main(['--pkg', 'io.github.segno_app.android.ts2', '--preview', 'x', '--list']), 0)
        out = buf.getvalue()
        self.assertIn('PlaybackDeviceTest', out); self.assertIn('LIST ', out); self.assertIn('PREVIEW ', out)

    def test_only_narrows_a_preview(self):
        import io, contextlib
        buf = io.StringIO()
        with unittest.mock.patch.object(run_suite, 'changed_files', return_value=[]), contextlib.redirect_stdout(buf):
            run_suite.main(['--pkg', 'io.github.segno_app.android.ts2', '--preview', 'x', '--list', '--only', 'SessionDeviceTest', 'Bat6DeepSleepDeviceTest'])
        self.assertIn('LIST 1 classes', buf.getvalue()); self.assertIn('left out: Bat6DeepSleepDeviceTest', buf.getvalue())


LOG = """INSTRUMENTATION_STATUS: test=a
There were 2 failures:
1) albumCovers(io.github.segno_app.android.Av4NoArtDeviceTest)
java.lang.AssertionError: expected cover from http://192.0.2.10:4533/rest at qa.invalid
\tat org.junit.Assert.fail(Assert.java:89)
2) second(io.github.segno_app.android.Av4NoArtDeviceTest)

java.lang.IllegalStateException: boom
FAILURES!!!
"""


class FailureDetailsTest(unittest.TestCase):
    def test_methods_and_first_assertion_line_scrubbed(self):
        got = run_suite.failure_details(LOG, '', qa_host='qa.invalid')
        # privacy: type and file:line stay, free message text (could be an artist/album name) is withheld
        self.assertEqual([m for m, _ in got], ['albumCovers', 'second'])
        self.assertTrue(got[0][1].startswith('java.lang.AssertionError: <message withheld>'), got)
        self.assertEqual(got[1][1], 'java.lang.IllegalStateException: <message withheld>')
        self.assertNotIn('boom', str(got)); self.assertNotIn('qa.invalid', str(got)); self.assertNotIn('4533', str(got))

    def test_library_names_never_pass_but_numbers_do(self):
        log = '1) m(io.github.segno_app.android.XTest)\njava.lang.AssertionError: Failed to assert: contains \"Abbey Road\" Pink Floyd\n\tat org.junit.Assert.fail(Assert.java:1)\n\tat io.github.segno_app.android.XTest.m(XTest.kt:146)\n2) n(io.github.segno_app.android.XTest)\njava.lang.AssertionError: expected:<3> but was:<2>\n\tat io.github.segno_app.android.XTest.n(XTest.kt:9)\n'
        got = run_suite.failure_details(log)
        self.assertEqual(got, [('m', 'java.lang.AssertionError: <message withheld> (XTest.kt:146)'),
                               ('n', 'java.lang.AssertionError: expected:<3> but was:<2> (XTest.kt:9)')])
        self.assertEqual(run_suite.failure_details('shortMsg=java.lang.IllegalStateException: Some Artist', '')[0][1],
                         'java.lang.IllegalStateException: <message withheld>')

    def test_crash_and_timeout_fall_back_to_a_reason(self):
        self.assertEqual(run_suite.failure_details('INSTRUMENTATION_RESULT: shortMsg=Process crashed.', ''), [('-', 'Process crashed.')])
        runner = 'with-lock: using device role secondary\nrun failed: instrumentation exceeded the 540 s limit\n'
        self.assertEqual(run_suite.failure_details('', runner), [('-', 'run failed: instrumentation exceeded the 540 s limit')])
        self.assertEqual(run_suite.failure_details('', '')[0][0], '-')

    def test_device_seconds_is_the_last_runner_step(self):
        self.assertEqual(run_suite.device_seconds('[   1.1s] installed app\n[ 541.8s] uninstalled and checked\n'), 541.8)
        self.assertIsNone(run_suite.device_seconds('with-lock: busy'))


if __name__ == '__main__':
    unittest.main()
