"""Unit tests for the shared apk_guard helper (no device, no aapt needed: the aapt dump is stubbed).
Run: python3 -m unittest discover -s tools/common/tests"""
import pathlib, sys, tempfile, unittest
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
import apk_guard  # noqa: E402


def fake_dump(identities, targets=None):
    """identities: {file name: package}; targets: {file name: instrumentation targetPackage}."""
    targets = targets or {}

    def dump(kind, apk, *rest):
        name = pathlib.Path(apk).name
        if kind == 'badging':
            return f"package: name='{identities[name]}' versionCode='1'\n"
        return f'E: manifest\n  E: instrumentation\n    A: android:targetPackage(0x01010021)="{targets[name]}"\n    E: other\n'
    return dump


class ApkGuardTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.dir = pathlib.Path(self.tmp.name)
        self.app = self.dir / 'app.apk'; self.test = self.dir / 'test.apk'
        self.app.write_bytes(b'x'); self.test.write_bytes(b'x')

    def verify(self, pkg, ident=None, targets=None, **kw):
        ident = ident or {'app.apk': pkg, 'test.apk': pkg + '.test'}
        targets = targets or {'test.apk': pkg}
        with mock.patch.object(apk_guard, '_aapt_dump', fake_dump(ident, targets)):
            return apk_guard.verify(pkg, kw.get('app', self.app), kw.get('test', self.test))

    def test_accepts_matching_apks_and_returns_the_resolved_paths(self):
        app, test = self.verify('io.github.segno_app.android.fx14')
        self.assertEqual((app, test), (self.app.resolve(), self.test.resolve()))

    def test_app_only_returns_none_for_test(self):
        with mock.patch.object(apk_guard, '_aapt_dump', fake_dump({'app.apk': 'io.github.segno_app.android.fx14'})):
            self.assertEqual(apk_guard.verify('io.github.segno_app.android.fx14', self.app), (self.app.resolve(), None))

    def test_protected_and_foreign_packages_are_refused_even_with_matching_apks(self):
        for pkg in ('io.github.segno_app.android', 'com.other', 'io.github.segno_app.androidx', ''):
            with self.subTest(pkg=pkg), self.assertRaises(SystemExit) as e:
                self.verify(pkg)
            self.assertIn('refusing package', str(e.exception))

    def test_require_isolated(self):
        apk_guard.require_isolated('io.github.segno_app.android.fx14')
        for pkg in ('io.github.segno_app.android', None):
            with self.subTest(pkg=pkg), self.assertRaises(SystemExit):
                apk_guard.require_isolated(pkg)

    def test_missing_files_fail_closed(self):
        for kw in ({'app': self.dir / 'gone.apk'}, {'test': self.dir / 'gone.apk'}):
            with self.subTest(kw=kw), self.assertRaises(SystemExit) as e:
                self.verify('io.github.segno_app.android.fx14', **kw)
            self.assertIn('does not exist', str(e.exception))

    def test_directory_instead_of_file_fails_closed(self):
        with self.assertRaises(SystemExit):
            self.verify('io.github.segno_app.android.fx14', app=self.dir)

    def test_wrong_identity_fails_closed(self):
        with self.assertRaises(SystemExit) as e:
            self.verify('io.github.segno_app.android.fx14', ident={'app.apk': 'io.github.segno_app.android', 'test.apk': 'io.github.segno_app.android.fx14.test'})
        self.assertIn('expected io.github.segno_app.android.fx14', str(e.exception))
        with self.assertRaises(SystemExit):
            self.verify('io.github.segno_app.android.fx14', ident={'app.apk': 'io.github.segno_app.android.fx14', 'test.apk': 'io.github.segno_app.android.other.test'})

    def test_test_apk_must_instrument_the_isolated_package(self):
        with self.assertRaises(SystemExit) as e:
            self.verify('io.github.segno_app.android.fx14', targets={'test.apk': 'io.github.segno_app.android'})
        self.assertIn('instruments', str(e.exception))

    def test_unreadable_apk_and_missing_aapt_fail_closed(self):
        with mock.patch.object(apk_guard, '_aapt', side_effect=SystemExit('apk_guard: aapt not found')), \
                self.assertRaises(SystemExit):
            apk_guard.verify('io.github.segno_app.android.fx14', self.app)
        with mock.patch.object(apk_guard, '_aapt', return_value='/nonexistent/aapt'), self.assertRaises(SystemExit):
            apk_guard.verify('io.github.segno_app.android.fx14', self.app)

    def test_instrumentation_apk(self):
        bench = self.dir / 'bench.apk'; bench.write_bytes(b'x')
        with mock.patch.object(apk_guard, '_aapt_dump', fake_dump({'bench.apk': 'io.github.segno_app.benchmark'}, {'bench.apk': 'io.github.segno_app.android.fx3'})):
            self.assertEqual(apk_guard.verify_instrumentation(bench, 'io.github.segno_app.benchmark', 'io.github.segno_app.android.fx3'), bench.resolve())
            for expected, target in (('io.github.segno_app.android', 'io.github.segno_app.android.fx3'), ('io.github.segno_app.benchmark', 'io.github.segno_app.android'),
                                     ('io.github.segno_app.android.fx3', 'io.github.segno_app.android.fx3'), ('io.github.segno_app.benchmark', 'io.github.segno_app.android')):
                with self.subTest(expected=expected, target=target), self.assertRaises(SystemExit):
                    apk_guard.verify_instrumentation(bench, expected, target)

    def test_verify_standard_checks_the_gradle_output_paths_and_returns_them(self):
        root = self.dir / 'repo'
        a = root / 'app/build/outputs/apk/debug/app-debug.apk'
        t = root / 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
        with self.assertRaises(SystemExit):
            apk_guard.verify_standard('io.github.segno_app.android.fx14', root)  # nothing built: fail closed
        for f in (a, t):
            f.parent.mkdir(parents=True); f.write_bytes(b'x')
        with mock.patch.object(apk_guard, '_aapt_dump', fake_dump({'app-debug.apk': 'io.github.segno_app.android.fx14', 'app-debug-androidTest.apk': 'io.github.segno_app.android.fx14.test'},
                                                                  {'app-debug-androidTest.apk': 'io.github.segno_app.android.fx14'})):
            self.assertEqual(apk_guard.verify_standard('io.github.segno_app.android.fx14', root), (a.resolve(), t.resolve()))

    def test_every_instrumentation_element_must_target_the_package(self):
        xml = ('E: manifest\n  E: instrumentation\n    A: android:targetPackage(0x1)="io.github.segno_app.android.fx14"\n'
               '  E: instrumentation\n    A: android:targetPackage(0x1)="%s"\n')
        def dump(kind, apk, *rest):
            return "package: name='io.github.segno_app.android.fx14.test'\n" if kind == 'badging' else xml % self._second
        with mock.patch.object(apk_guard, '_aapt_dump', dump):
            self._second = 'io.github.segno_app.android.fx14'
            apk_guard._check(self.test, 'io.github.segno_app.android.fx14.test', target='io.github.segno_app.android.fx14')
            self._second = 'io.github.segno_app.android'
            with self.assertRaises(SystemExit):
                apk_guard._check(self.test, 'io.github.segno_app.android.fx14.test', target='io.github.segno_app.android.fx14')

    def test_no_instrumentation_element_fails_closed(self):
        with mock.patch.object(apk_guard, '_aapt_dump', lambda kind, *a: "package: name='io.github.segno_app.android.fx14.test'\n" if kind == 'badging' else 'E: manifest\n'):
            with self.assertRaises(SystemExit):
                apk_guard._check(self.test, 'io.github.segno_app.android.fx14.test', target='io.github.segno_app.android.fx14')

    def test_aapt_is_chosen_by_numeric_version(self):
        found = ['/x/build-tools/9.0.0/aapt', '/x/build-tools/37.0.0/aapt', '/x/build-tools/34.0.0/aapt']
        with mock.patch.object(apk_guard.glob, 'glob', side_effect=lambda pattern: found if 'homebrew' in pattern else []):
            self.assertEqual(apk_guard._aapt(), '/x/build-tools/37.0.0/aapt')

    def test_non_utf8_aapt_output_is_decoded_not_crashed(self):
        done = mock.Mock(stdout=b"package: name='io.github.segno_app.android.fx14' label='\xff\xfe'\n")
        with mock.patch.object(apk_guard, '_aapt', return_value='aapt'), mock.patch.object(apk_guard.subprocess, 'run', return_value=done):
            self.assertIn('io.github.segno_app.android.fx14', apk_guard._aapt_dump('badging', 'x.apk'))

    def test_strict_package_name_rule(self):
        for pkg in ('io.github.segno_app.android.', 'io.github.segno_app.android..x', 'io.github.segno_app.android.X', 'io.github.segno_app.android.a-b', 'io.github.segno_app.android.1a',
                    'io.github.segno_app.android.a b', 'io.github.segno_app.android.a\n', 'io.github.segno_app.android/x'):
            with self.subTest(pkg=pkg), self.assertRaises(SystemExit):
                apk_guard.require_isolated(pkg)
        for pkg in ('io.github.segno_app.android.fx14', 'io.github.segno_app.android.p47b', 'io.github.segno_app.android.g3fixes', 'io.github.segno_app.android.a.b'):
            apk_guard.require_isolated(pkg)


    # io.github.segno_app.android is the owner's app: never a leftover, never uninstalled or cleared; installing over it stays allowed on the primary only.

    def test_protected_set_is_unchanged(self):
        self.assertEqual(apk_guard.PROTECTED, frozenset({'io.github.segno_app.android'}))
        self.assertEqual(apk_guard.PROTECTED, apk_guard._devices().PROTECTED)

    def test_the_owner_app_is_not_a_leftover(self):
        installed = ['io.github.segno_app.android']
        with mock.patch.object(apk_guard, 'installed_segno_packages', return_value=installed):
            self.assertEqual(apk_guard.assert_no_segno_packages('secondary'), [])
        with mock.patch.object(apk_guard, 'installed_segno_packages', return_value=installed + ['io.github.segno_app.android.sg1']), \
                self.assertRaises(SystemExit) as e:
            apk_guard.assert_no_segno_packages('secondary')
        self.assertIn('io.github.segno_app.android.sg1', str(e.exception))

    def test_the_owner_app_is_never_uninstalled_or_cleared(self):
        # require_isolated guards every uninstall and pm clear.
        for pkg in ('io.github.segno_app.android', 'io.github.segno_app.android.test'):
            with self.subTest(pkg=pkg):
                with self.assertRaises(SystemExit) as e:
                    apk_guard.require_isolated(pkg)
                self.assertIn('refusing package', str(e.exception))

    def test_runner_and_sweep_leftover_checks_allow_the_owner_app(self):
        # With the owner's app installed on the primary, no class may report it as a leftover: one rule, apk_guard.is_leftover,
        # used by the runner and the sweep too.
        for pkg in ('io.github.segno_app.android', 'io.github.segno_app.android.test'):
            self.assertFalse(apk_guard.is_leftover(pkg), pkg)
        for pkg in ('io.github.segno_app.android.sg1', 'io.github.segno_app.android.sg1.test', 'io.github.segno_app.android.demo2', 'io.github.segno_app.android.demo.test'):
            self.assertTrue(apk_guard.is_leftover(pkg), pkg)
        here = pathlib.Path(__file__).resolve().parents[1]
        for script in ('run_instrumentation.py', 'package_sweep.py'):
            source = (here / script).read_text()
            with self.subTest(script=script):
                self.assertIn('apk_guard.is_leftover(', source)
                self.assertNotIn('not in apk_guard.PROTECTED]', source)

    def test_test_builds_next_to_the_owner_app_stay_isolated(self):
        for pkg in ('io.github.segno_app.android.sg1', 'io.github.segno_app.android.demo', 'io.github.segno_app.android.demo2'):
            apk_guard.require_isolated(pkg)


if __name__ == '__main__':
    unittest.main()
