"""tools/common/secret_scan.py: finds property values and fixed patterns, never prints the value."""
import os, pathlib, subprocess, sys, tempfile, unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
SCRIPT = ROOT / 'tools/common/secret_scan.py'
FAKE_HOST = 'fakehost-for-test'
FAKE_USER = 'fakeuser1'
FAKE_PASSWORD = 'pw-for-unit-test-only'


class SecretScan(unittest.TestCase):
    def make_repo(self, files, dev_props=None, release_props=None):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = pathlib.Path(tmp.name) / 'home'
        repo = pathlib.Path(tmp.name) / 'repo'
        home.mkdir()
        repo.mkdir()
        if dev_props is not None:
            (home / '.segno-dev.properties').write_text(dev_props)
        if release_props is not None:
            (home / '.segno-release.properties').write_text(release_props)
        for name, text in files.items():
            (repo / name).parent.mkdir(parents=True, exist_ok=True)
            (repo / name).write_text(text)
        subprocess.run(['git', 'init', '-q'], cwd=repo, check=True)
        subprocess.run(['git', 'add', '-A'], cwd=repo, check=True)
        return home, repo

    def scan(self, home, repo):
        env = dict(os.environ, HOME=str(home))
        return subprocess.run([sys.executable, str(SCRIPT), '--root', str(repo)], env=env,
                              capture_output=True, text=True, timeout=60)

    PROPS = (f'segno.qa.serverUrl=http://{FAKE_HOST}:4533\nsegno.qa.username={FAKE_USER}\n'
             f'segno.qa.password={FAKE_PASSWORD}\n')

    def test_clean_repo_passes(self):
        home, repo = self.make_repo({'a.md': 'Use <qa-host> and <qa-user>.\n'}, self.PROPS)
        result = self.scan(home, repo)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_property_values_are_found_without_printing_them(self):
        files = {'docs/x.md': f'ok\nserver {FAKE_HOST.upper()}:4533\n', 'src/t.kt': f'val p = "{FAKE_PASSWORD}"\n'}
        home, repo = self.make_repo(files, self.PROPS)
        result = self.scan(home, repo)
        self.assertEqual(result.returncode, 1)
        out = result.stdout + result.stderr
        self.assertIn('docs/x.md:2: .segno-dev.properties:segno.qa.serverUrl', result.stdout)
        self.assertIn('src/t.kt:1: .segno-dev.properties:segno.qa.password', result.stdout)
        for secret in (FAKE_HOST, FAKE_PASSWORD, FAKE_USER):
            self.assertNotIn(secret.lower(), out.lower())

    def test_a_bare_host_alias_is_found(self):
        props = 'segno.devhost.ssh=devhostalias\n'
        home, repo = self.make_repo({'a.md': 'origin is devhostalias:/opt/repositories/x.git\n'}, props)
        result = self.scan(home, repo)
        self.assertEqual(result.returncode, 1)
        self.assertIn('a.md:1: .segno-dev.properties:segno.devhost.ssh', result.stdout)

    def test_release_properties_are_scanned(self):
        home, repo = self.make_repo({'n.md': 'storepass: s3cretStoreValue\n'}, None,
                                    'storePassword=s3cretStoreValue\nkeyAlias=abcd\n')
        result = self.scan(home, repo)
        self.assertEqual(result.returncode, 1)
        self.assertIn('n.md:1: .segno-release.properties:storePassword', result.stdout)
        self.assertNotIn('s3cretStoreValue', result.stdout + result.stderr)

    def test_fixed_patterns_without_any_properties_file(self):
        files = {'c.md': 'ip ' + '192.' + '168.1.20\n',
                 'd.md': 'ip ' + '10.' + '1.2.3\n', 'e.md': 'ip ' + '172.' + '16.0.9\n'}
        home, repo = self.make_repo(files)
        result = self.scan(home, repo)
        self.assertEqual(result.returncode, 1)
        self.assertIn('absent', result.stderr)
        for line in ('c.md:1: fixed:private-ip',
                     'd.md:1: fixed:private-ip', 'e.md:1: fixed:private-ip'):
            self.assertIn(line, result.stdout)
        self.assertNotIn('168.1.20', result.stdout)

    def test_harmless_addresses_pass(self):
        files = {'a.md': 'emulator 10.0.2.2, loopback 127.0.0.1, doc 192.0.2.10, version 1.10.2.3.4, 8.8.8.8\n'}
        home, repo = self.make_repo(files)
        self.assertEqual(self.scan(home, repo).returncode, 0)

    def test_untracked_files_are_ignored(self):
        home, repo = self.make_repo({'a.md': 'fine\n'}, self.PROPS)
        (repo / 'untracked.md').write_text(f'{FAKE_HOST}\n')
        self.assertEqual(self.scan(home, repo).returncode, 0)

    def test_path_matching_a_value_is_redacted_not_printed(self):
        home, repo = self.make_repo({f'docs/{FAKE_USER}-notes.md': 'text\n'}, self.PROPS)
        result = self.scan(home, repo)
        self.assertEqual(result.returncode, 1)
        self.assertIn('<redacted-path:', result.stdout)
        self.assertNotIn(FAKE_USER, result.stdout + result.stderr)

    def test_malformed_url_does_not_crash_or_echo(self):
        home, repo = self.make_repo({'a.md': 'fine\n'}, 'segno.qa.serverUrl=http://[bad-host-value\n')
        result = self.scan(home, repo)
        self.assertNotEqual(result.returncode, 2, result.stderr)
        self.assertNotIn('Traceback', result.stderr)
        self.assertNotIn('bad-host-value', result.stdout + result.stderr)

    def test_binary_files_and_the_scanner_itself_are_scanned(self):
        home, repo = self.make_repo({}, self.PROPS)
        (repo / 'blob.bin').write_bytes(b'\0\1' + FAKE_PASSWORD.encode() + b'\0')
        (repo / 'tools' / 'common').mkdir(parents=True)
        (repo / 'tools/common/secret_scan.py').write_text(f'x = "{FAKE_PASSWORD}"\n')
        subprocess.run(['git', 'add', '-A'], cwd=repo, check=True)
        result = self.scan(home, repo)
        self.assertIn('blob.bin:1: .segno-dev.properties:segno.qa.password', result.stdout)
        self.assertIn('tools/common/secret_scan.py:1: .segno-dev.properties:segno.qa.password', result.stdout)

    def test_short_values_are_ignored_by_design(self):
        home, repo = self.make_repo({'a.md': 'abc xyz\n'}, 'segno.qa.password=abc\n')
        self.assertEqual(self.scan(home, repo).returncode, 0)

    def test_split_values_are_found_with_source_line(self):
        pw = FAKE_PASSWORD
        half = len(pw) // 2
        files = {
            'plus.kt': f'val a = "{pw[:half]}" + "{pw[half:]}"\n',
            'adjacent.kt': f'val a = "{pw[:half]}" "{pw[half:]}"\n',
            'multi.kt': f'val a = "{pw[:half]}" +\n    "{pw[half:]}"\n',
            'backslash.sh': f'x={pw[:half]}\\\n{pw[half:]}\n',
            'wrapped.txt': f'first line\n{pw[:half]}\n{pw[half:]} rest\n',
        }
        home, repo = self.make_repo(files, self.PROPS)
        result = self.scan(home, repo)
        key = '.segno-dev.properties:segno.qa.password'
        self.assertIn(f'plus.kt:1: {key}', result.stdout)
        self.assertIn(f'adjacent.kt:1: {key}', result.stdout)
        self.assertIn(f'multi.kt:1: {key}', result.stdout)
        self.assertIn(f'backslash.sh:1: {key}', result.stdout)
        self.assertIn(f'wrapped.txt:2: {key}', result.stdout)
        self.assertNotIn(pw[:half], result.stdout)

    def test_colon_separated_and_escaped_properties_are_scanned(self):
        props = 'segno.qa.password : spaced\\u0041value\nsegno.qa.username=\\\n    cont-user-val\n'
        home, repo = self.make_repo({'a.md': 'x spacedAvalue y\nz cont-user-val\n'}, props)
        result = self.scan(home, repo)
        self.assertIn('a.md:1: .segno-dev.properties:segno.qa.password', result.stdout)
        self.assertIn('a.md:2: .segno-dev.properties:segno.qa.username', result.stdout)

    def test_this_repository_is_clean(self):
        # Uses the real ~/.segno-*.properties when present; skipped values are fine.
        result = subprocess.run([sys.executable, str(SCRIPT), '--root', str(ROOT)], capture_output=True,
                                text=True, timeout=120)
        self.assertEqual(result.returncode, 0, result.stdout)


if __name__ == '__main__':
    unittest.main()
