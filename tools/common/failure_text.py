"""Privacy filter for failure lines in summaries, results.json and the nightly report (TS-2).

Assertion messages of the device tests can quote the real QA library (an artist, album or track name, e.g. from a Compose
`hasText(...)` assertion). Rule, kept deliberately simple:

  A failure line keeps the exception TYPE and the FILE:LINE of the first test-code frame. The free message after the type is
  kept only when it is clearly just numbers/ids/comparison words, i.e. every word is in SAFE_WORDS (or is not a word at all:
  digits, punctuation) and it contains no quote characters. Anything else is replaced by `<message withheld>`.

The full text stays in build/qa/<Class>-<role>.log (git-ignored, local) for whoever debugs the failure. The QA host, IPv4 and
IPv6 addresses are scrubbed from every line that is kept.
"""
import base64, re
from urllib.parse import urlsplit

SAFE_WORDS = frozenset('''expected actual but was were null true false equal equals size count index position item items element
    elements got found less greater than least most instead assertion failed timeout timed ms seconds waiting'''.split())
IPV4 = re.compile(r'\b\d{1,3}(?:\.\d{1,3}){3}\b')
IPV6 = re.compile(r'(?<![\w:])(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}(?![\w:])')
FRAME = re.compile(r'^\s*at\s+(?P<where>[\w.$<>]+)\((?P<file>[\w$-]+\.kt):(?P<line>\d+)\)')
WITHHELD = '<message withheld>'
KNOWN = ('Process crashed.', 'Process crashed')   # the framework's own crash text (shortMsg)
LIMIT = 200


def secret_forms(value, url=False):
    """Every form of [value] a log could show: the value and its base64 encoding, and for a URL also its host and
    host:port on their own (a connect error names those, not the URL). Longest first."""
    forms = {value, base64.b64encode(value.encode()).decode()}
    if url:
        parts = urlsplit(value)
        host = parts.hostname
        if host:
            forms.add(host)
            netloc = parts.netloc.rsplit('@', 1)[-1]
            if netloc != host:
                forms.add(netloc)
            if parts.port is not None:
                forms.add(f'{host}:{parts.port}')
    return sorted((f for f in forms if f), key=len, reverse=True)


def scrub(line, qa_host=None):
    """No QA host, no IP address, at most LIMIT characters."""
    if qa_host:
        line = line.replace(qa_host, '<qa-host>')
    line = IPV6.sub('<ip>', IPV4.sub('<ip>', line)).strip()
    return line if len(line) <= LIMIT else line[:LIMIT - 3] + '...'


def safe_message(message):
    if not message:
        return True
    if '"' in message or "'" in message or '`' in message:
        return False
    return all(w.lower() in SAFE_WORDS for w in re.findall(r'[^\W\d_]+', message))  # letters of any script


def split_type(line):
    """('java.lang.AssertionError', 'message') from an exception line; the type is empty when the line is not one."""
    m = re.match(r'^\s*((?:[a-z_]\w*\.)+[A-Z][\w$]*|[A-Z]\w*(?:Error|Exception|Failure))\s*(?::\s*(.*))?$', line)
    return (m.group(1), m.group(2) or '') if m else ('', line)


def redact(exception_line, frame_line='', qa_host=None):
    """The safe failure line: `<type>[: <numeric message>|<message withheld>] (File.kt:123)`."""
    etype, message = split_type(exception_line.strip())
    if exception_line.strip() in KNOWN:
        return exception_line.strip()
    if not etype:                       # not recognisably an exception line: nothing of it is trustworthy
        text = WITHHELD
    else:
        text = etype if not message else (f'{etype}: {message}' if safe_message(message) else f'{etype}: {WITHHELD}')
    m = FRAME.match(frame_line or '')
    if m:
        text += f' ({m.group("file")}:{m.group("line")})'
    return scrub(text, qa_host)


def first_test_frame(lines):
    """The first stack frame of the lines that points into test code (io.github.segno_app.android... .kt), else the first .kt frame."""
    frames = [l for l in lines if FRAME.match(l)]
    for l in frames:
        if 'io.github.segno_app.android' in l and 'Test' in l: return l
    return frames[0] if frames else ''


RUNNER_PREFIXES = ('run failed:', 'apk_guard:', 'devices:', 'with-lock:', 'leftover', 'cleanup', 'no instrumentation log')


def sanitize(line, qa_host=None):
    """Idempotent filter for a failure line that may come from any version of run_suite (the nightly report applies it again,
    so results.json of an older tested commit cannot leak a name). Our own runner error lines pass (scrubbed); an exception
    line goes through redact(); anything else is withheld."""
    line = (line or '').strip()
    if line.startswith(RUNNER_PREFIXES) or line in KNOWN:
        return scrub(line, qa_host)
    m = re.match(r'^(.*?)(?: \(([\w$-]+\.kt:\d+)\))?$', line)
    head, loc = m.group(1), m.group(2)
    etype, message = split_type(head)
    text = WITHHELD if not etype else (etype if not message else (f'{etype}: {message}' if safe_message(message) else f'{etype}: {WITHHELD}'))
    return scrub(text + (f' ({loc})' if loc else ''), qa_host)
