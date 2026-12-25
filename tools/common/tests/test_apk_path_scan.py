"""tools/common/apk_path_scan.py: finds the home path and /Users/ in any entry, never prints the match."""
import io, os, pathlib, subprocess, sys, tempfile, unittest, zipfile

ROOT = pathlib.Path(__file__).resolve().parents[3]
SCRIPT = ROOT / 'tools/common/apk_path_scan.py'
FAKE_HOME = '/opt/fakehome-for-test/sandbox'
FAKE_USER_PATH = '/Users/fakeuser-for-test/Documents/proj'


def make_zip(entries):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
        for name, data in entries.items():
            z.writestr(name, data)
    return buf.getvalue()


class ApkPathScan(unittest.TestCase):
    def scan(self, entries, home=FAKE_HOME, file_name='t.apk'):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        apk = pathlib.Path(tmp.name) / file_name
        apk.write_bytes(make_zip(entries))
        env = dict(os.environ, HOME=home)
        return subprocess.run([sys.executable, '-I', str(SCRIPT), str(apk)], env=env,
                              capture_output=True, text=True, timeout=60)

    def test_clean_archive_passes(self):
        r = self.scan({'classes.dex': b'\0dex\0/data/user/0/', 'lib/arm64-v8a/liba.so': b'\x7fELF\0--cc=clang\0'})
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('clean', r.stdout)

    def test_home_path_in_native_library_fails_without_printing_it(self):
        r = self.scan({'lib/arm64-v8a/libavcodec.so': b'\x7fELF\0--ar=' + FAKE_HOME.encode() + b'/llvm-ar\0'})
        self.assertEqual(r.returncode, 1)
        self.assertIn('lib/arm64-v8a/libavcodec.so', r.stdout)
        self.assertNotIn('fakehome', r.stdout + r.stderr)

    def test_users_prefix_of_any_user_fails(self):
        r = self.scan({'assets/x.bin': b'\0\0' + FAKE_USER_PATH.encode() + b'\0'})
        self.assertEqual(r.returncode, 1)
        self.assertIn('assets/x.bin', r.stdout)
        self.assertNotIn('fakeuser', r.stdout + r.stderr)

    def test_nested_archive_is_searched(self):
        inner = make_zip({'a/b.so': b'x' + FAKE_USER_PATH.encode()})
        r = self.scan({'libs/inner.jar': inner})
        self.assertEqual(r.returncode, 1)
        self.assertIn('libs/inner.jar!a/b.so', r.stdout)

    def test_unreadable_archive_is_a_usage_error(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        bad = pathlib.Path(tmp.name) / 'bad.apk'
        bad.write_bytes(b'not a zip')
        r = subprocess.run([sys.executable, '-I', str(SCRIPT), str(bad)], capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 2)


if __name__ == '__main__':
    unittest.main()
