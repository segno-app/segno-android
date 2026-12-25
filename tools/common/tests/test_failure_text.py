"""TS-2b: the privacy filter treats letters of every script as words, so non-Latin library names are withheld."""
import pathlib, sys, unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
import failure_text as ft  # noqa: E402


class UnicodeWordsTest(unittest.TestCase):
    NAMES = ('Кино', 'Аквариум', '宇多田ヒカル', 'Ελληνικά', 'Beyoncé', 'Sigur Rós', 'Mötley')

    def test_names_in_any_script_are_withheld(self):
        for name in self.NAMES:
            line = f'java.lang.AssertionError: expected:<{name}> but was:<{name}2>'
            self.assertFalse(ft.safe_message(f'expected:<{name}> but was:<x>'), name)
            for out in (ft.redact(line), ft.sanitize(line)):
                self.assertIn(ft.WITHHELD, out, name)
                self.assertNotIn(name, out)

    def test_cjk_in_brackets_and_cyrillic_pair(self):
        for line in ('org.junit.ComparisonFailure: expected:<[宇多田ヒカル]> but was:<[]>',
                     'java.lang.AssertionError: expected:<Кино> but was:<Аквариум>'):
            self.assertIn(ft.WITHHELD, ft.redact(line))
            self.assertIn(ft.WITHHELD, ft.sanitize(line))

    def test_numeric_and_vocabulary_messages_still_pass(self):
        line = 'java.lang.AssertionError: expected:<3> but was:<4>'
        self.assertEqual(ft.redact(line), line)
        self.assertEqual(ft.sanitize(line), line)



class SecretFormsTest(unittest.TestCase):
    """The QA-Segno URL's host and host:port are scrubbed on their own too."""

    def test_url_gives_the_value_its_base64_the_host_and_host_port(self):
        import base64
        url = 'http://qa.invalid:4533/'
        forms = ft.secret_forms(url, url=True)
        for form in (url, base64.b64encode(url.encode()).decode(), 'qa.invalid', 'qa.invalid:4533'):
            self.assertIn(form, forms)
        self.assertEqual(forms, sorted(forms, key=len, reverse=True))

    def test_a_connect_error_line_loses_the_host(self):
        line = 'java.net.ConnectException: Failed to connect to qa.invalid/192.0.2.7:4533; Unable to resolve host "qa.invalid"'
        for form in ft.secret_forms('http://qa.invalid:4533', url=True):
            line = line.replace(form, '<QA-Segno>')
        self.assertNotIn('qa.invalid', line)

    def test_a_plain_value_has_no_host_forms(self):
        self.assertEqual(len(ft.secret_forms('a-password')), 2)

if __name__ == '__main__':
    unittest.main()
