"""tools/common/*.py must stay parseable on /usr/bin/python3 (3.9): the nightly and its helpers run there."""
import ast, pathlib, unittest

COMMON = pathlib.Path(__file__).resolve().parents[1]


class Py39ParseTest(unittest.TestCase):
    def test_every_common_script_parses_as_python_39(self):
        files = sorted(COMMON.glob('*.py'))
        self.assertTrue(files)
        for f in files:
            with self.subTest(f=f.name):
                ast.parse(f.read_text(), filename=str(f), feature_version=(3, 9))
