"""javaprops.py parses like java.util.Properties; the secret scan, run_instrumentation.py and dhu-vm.sh share it."""
import os, pathlib, subprocess, sys, tempfile, unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'tools/common'))
import javaprops  # noqa: E402


class JavaProps(unittest.TestCase):
    def test_syntax(self):
        text = ('# comment\n! other\n\n'
                'a=1\nb : 2\nc 3\n  d  =  four words \ne=x\\\n   y\nf=\\u0041\\tB\\\\\nm\\=n=v\ng=1\ng=2\nh=\n'
                '#z=no\n')
        p = javaprops.parse_text(text)
        self.assertEqual(p['a'], '1')
        self.assertEqual(p['b'], '2')
        self.assertEqual(p['c'], '3')
        self.assertEqual(p['d'], 'four words ')
        self.assertEqual(p['e'], 'xy')
        self.assertEqual(p['f'], 'A\tB\\')
        self.assertEqual(p['m=n'], 'v')
        self.assertEqual(p['g'], '2')
        self.assertEqual(p['h'], '')
        self.assertNotIn('z', p)

    def test_crlf_and_missing_file(self):
        self.assertEqual(javaprops.parse_text('a=1\r\nb=2\r\n'), {'a': '1', 'b': '2'})
        self.assertEqual(javaprops.parse_file('/nonexistent/none.properties'), {})


class Consumers(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.props = pathlib.Path(tmp.name) / 'p.properties'
        self.env = {k: v for k, v in os.environ.items() if k not in ('SEGNO_QA_HOST', 'SEGNO_QA_MUSIC_DIR', 'SEGNO_ADB_HOST', 'ADB_SERVER_SOCKET')}
        self.env['SEGNO_PROPERTIES'] = str(self.props)
        self.env['HOME'] = tmp.name

    def sh(self, script, *args):
        return subprocess.run(['bash', '-c', script, 'x', *args], env=self.env, capture_output=True, text=True,
                              timeout=60, cwd=ROOT)

    def test_dhu_start_fails_clearly_without_adb_host(self):
        self.props.write_text('')
        r = self.sh('scripts/dhu-vm.sh start')
        self.assertEqual(r.returncode, 1)
        self.assertIn('no adb host', r.stderr)


if __name__ == '__main__':
    unittest.main()
