"""Tests for tools/common/paths.py and scripts/lib/paths.sh: default (VM) and SEGNO_WORK_ROOT override.
Run: python3 -m unittest discover -s tools/common/tests"""
import os, pathlib, subprocess, sys, unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'tools' / 'common'))
import paths  # noqa: E402

HOME_DOCS = pathlib.Path.home() / 'Documents'


class PathsPy(unittest.TestCase):
    def test_default_is_vm_layout(self):
        with mock.patch.dict(os.environ):
            os.environ.pop('SEGNO_WORK_ROOT', None)
            self.assertEqual(paths.work_root(), HOME_DOCS)
            self.assertEqual(paths.repo(), HOME_DOCS / 'segno-android')
            self.assertEqual(paths.worktrees(), HOME_DOCS / 'segno-android-wt')
            self.assertEqual(paths.release_dir(), HOME_DOCS / 'segno-android-release')

    def test_env_override_with_trailing_slash(self):
        with mock.patch.dict(os.environ, {'SEGNO_WORK_ROOT': '/work/work/'}):
            self.assertEqual(paths.repo(), pathlib.Path('/work/work/segno-android'))
            self.assertEqual(paths.worktrees(), pathlib.Path('/work/work/segno-android-wt'))
            self.assertEqual(paths.release_dir(), pathlib.Path('/work/work/segno-android-release'))

    def test_checkout_is_this_repo(self):
        self.assertEqual(paths.checkout(), ROOT)


class PathsSh(unittest.TestCase):
    def run_sh(self, **env):
        e = {k: v for k, v in os.environ.items() if k != 'SEGNO_WORK_ROOT'}
        e.update(env)
        out = subprocess.run(['bash', str(ROOT / 'scripts/lib/paths.sh'), '--print'], env=e, capture_output=True, text=True, check=True).stdout
        return dict(line.split('=', 1) for line in out.splitlines())

    def test_default(self):
        d = self.run_sh()
        self.assertEqual(d['SEGNO_WORK_ROOT'], str(HOME_DOCS))
        self.assertEqual(d['SEGNO_WT_ROOT'], str(HOME_DOCS) + '/segno-android-wt')
        self.assertEqual(d['SEGNO_CHECKOUT'], str(ROOT))

    def test_override_matches_python(self):
        d = self.run_sh(SEGNO_WORK_ROOT='/x/work')
        self.assertEqual(d['SEGNO_REPO'], '/x/work/segno-android')
        self.assertEqual(d['SEGNO_RELEASE_DIR'], '/x/work/segno-android-release')
        with mock.patch.dict(os.environ, {'SEGNO_WORK_ROOT': '/x/work'}):
            self.assertEqual(d['SEGNO_WT_ROOT'], str(paths.worktrees()))



class Consumers(unittest.TestCase):
    """Real consumer scripts with stubbed commands."""

    def test_with_lock_creates_missing_lock_dir(self):
        import tempfile
        with tempfile.TemporaryDirectory() as t:
            d = pathlib.Path(t) / 'a b' / 'locks'
            r = subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'unit', 'echo', 'ran'],
                               env=dict(os.environ, SEGNO_LOCK_DIR=str(d)), capture_output=True, text=True, timeout=30)
            self.assertEqual((r.returncode, r.stdout.strip()), (0, 'ran'), r.stderr)
            self.assertFalse((d / 'segno-unit.lock').exists())

    def test_with_lock_fails_clearly_on_unusable_lock_dir(self):
        import tempfile
        with tempfile.NamedTemporaryFile() as f:  # a file where the dir should be
            r = subprocess.run(['bash', str(ROOT / 'scripts/with-lock.sh'), 'unit', 'echo', 'ran'],
                               env=dict(os.environ, SEGNO_LOCK_DIR=f.name), capture_output=True, text=True, timeout=30)
            self.assertNotEqual(r.returncode, 0)
            self.assertIn('SEGNO_LOCK_DIR', r.stderr)


if __name__ == '__main__':
    unittest.main()
