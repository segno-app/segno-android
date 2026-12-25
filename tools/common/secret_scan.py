#!/usr/bin/env python3
"""Fail if a tracked file contains a secret or a network identifier.

Reads ~/.segno-dev.properties and ~/.segno-release.properties at runtime (each is skipped if absent;
Java .properties syntax via javaprops.py, the same parser as Gradle and the QA scripts) and also
applies a fixed pattern list (private IPv4 addresses). Scans the content AND the
path of every `git ls-files` entry, including binary files and this file. Output lists
`path:line: <key name>` only; a matched value is never printed, and a path that itself matches is
shown as `<redacted-path:HASH>`.

Detected: a value on one line (case-insensitive), a URL's hostname, a keystore file's basename, and
a value split over adjacent lines or adjacent string literals ("ab" + "cd", "ab" "cd", trailing
backslash, quote at line end/start); a split with no marker at all is joined only for values of 8+
characters, because plain prose wrapping would otherwise cause false hits.

Known limits (documented, not detected): values shorter than 4 characters are ignored (they would
match ordinary words) and so is the non-secret `keyAlias`; values hidden by encoding (base64, hex,
\\u escapes, UTF-16), by splitting into 3+ pieces across expressions, or by building them with code.
Every value, host names and SSH aliases included, matches as a case-insensitive substring, so a short alias
that is part of an ordinary word fails the scan too: the hit names the property key, not the word.

Usage: python3 tools/common/secret_scan.py [--root DIR]
Exit status: 0 clean, 1 findings, 2 usage/git error.
"""
import hashlib
import os
import re
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import javaprops  # noqa: E402

PROPERTY_FILES = ("~/.segno-dev.properties", "~/.segno-release.properties")
IGNORED_KEYS = {"keyAlias"}
MIN_VALUE_LEN = 4
PLAIN_JOIN_MIN_LEN = 8
# (key name shown in the report, compiled regex). Built from fragments so this file does not match itself.
FIXED_PATTERNS = (
    (
        "fixed:private-ip",
        re.compile(
            r"(?<![\d.])(?:192\.168\.\d{1,3}\.\d{1,3}"
            r"|10\.(?!0\.2\.\d)\d{1,3}\.\d{1,3}\.\d{1,3}"
            r"|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})(?![\d])"
        ),
    ),
)
_HOST_RE = re.compile(r"^[A-Za-z][A-Za-z0-9+.-]*://(?:[^/@?#]*@)?(\[[^\]]*\]|[^/:?#]*)")
_TAIL_MARK = re.compile(r"""(?:["']\s*\+?|\\)\s*$""")
_HEAD_MARK = re.compile(r"""^\s*(?:\+\s*)?["']?""")
_INLINE_CONCAT = re.compile(r"""["']\s*\+?\s*["']""")


def parse_properties(path):
    """Return {key: value} from a Java properties file, {} if absent."""
    return javaprops.parse_file(path)


def _host_of(url):
    m = _HOST_RE.match(url)
    return m.group(1).strip("[]") if m else None


def runtime_needles(prop_files=PROPERTY_FILES):
    """Return [(label, needle)] for every secret-ish property value."""
    needles = []
    for pf in prop_files:
        label = os.path.basename(os.path.expanduser(pf))
        for key, value in parse_properties(pf).items():
            if key in IGNORED_KEYS or len(value) < MIN_VALUE_LEN:
                continue
            candidates = [value]
            if "url" in key.lower():
                host = _host_of(value)
                if host:
                    candidates.append(host)
            if "file" in key.lower() and "/" in value:
                candidates.append(os.path.basename(value))
            for cand in dict.fromkeys(candidates):
                if len(cand) >= MIN_VALUE_LEN:
                    needles.append((f"{label}:{key}", cand))
    return needles


def _joined_hit(a, b, needle):
    """True if `needle` spans the boundary of adjacent lines a, b (after removing continuation marks)."""
    low = needle.lower()
    a2, b2 = a.rstrip(), b.lstrip()
    marked = bool(_TAIL_MARK.search(a2)) or bool(re.match(r"""\s*(?:\+|["'])""", b))
    if not marked and len(needle) < PLAIN_JOIN_MIN_LEN:
        return False
    a2 = _TAIL_MARK.sub("", a2).rstrip() if marked else a2
    b2 = _HEAD_MARK.sub("", b2) if marked else b2
    joined = (a2 + b2).lower()
    return low in joined and low not in a.lower() and low not in b.lower()


def scan_text(text, needles, fixed=FIXED_PATTERNS):
    """Yield (line number, key name) for each matching line and key."""
    lines = text.splitlines()
    candidates = list(needles)
    for n, line in enumerate(lines, 1):
        low = line.lower()
        collapsed = _INLINE_CONCAT.sub("", low)
        seen = set()
        for key, needle in candidates:
            if key in seen:
                continue
            nl = needle.lower()
            if nl in low or nl in collapsed:
                seen.add(key)
                yield n, key
        for key, rx in fixed:
            if key not in seen and rx.search(line):
                seen.add(key)
                yield n, key
        if n < len(lines):
            nxt = lines[n]
            for key, needle in candidates:
                if key not in seen and _joined_hit(line, nxt, needle):
                    seen.add(key)
                    yield n, key


def tracked_files(root):
    res = subprocess.run(["git", "-C", root, "ls-files", "-z"], capture_output=True, check=True)
    return [p for p in res.stdout.decode("utf-8", "replace").split("\0") if p]


def _decode(data):
    # Binary files are scanned too: latin-1 keeps every byte, so ASCII values are still found.
    return data.decode("latin-1") if b"\0" in data else data.decode("utf-8", "replace")


def display_path(rel, needles):
    """The path for diagnostics: replaced by a hash if the path itself matches a value or pattern."""
    if any(True for _ in scan_text(rel, needles)):
        return "<redacted-path:" + hashlib.sha1(rel.encode("utf-8", "replace")).hexdigest()[:8] + ">"
    return rel


def scan_repo(root, needles=None):
    """Return a list of (display path, line, key) findings for tracked files (path matches use line 0)."""
    if needles is None:
        needles = runtime_needles()
    findings = []
    for rel in tracked_files(root):
        shown = display_path(rel, needles)
        for _, key in scan_text(rel, needles):
            findings.append((shown, 0, key))
        try:
            with open(os.path.join(root, rel), "rb") as fh:
                data = fh.read()
        except OSError:
            continue
        for n, key in scan_text(_decode(data), needles):
            findings.append((shown, n, key))
    return findings


def main(argv):
    root = None
    if "--root" in argv:
        root = argv[argv.index("--root") + 1]
    if root is None:
        root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    present = [p for p in PROPERTY_FILES if parse_properties(p)]
    if len(present) < len(PROPERTY_FILES):
        print(
            f"secret_scan: {len(PROPERTY_FILES) - len(present)} properties file(s) "
            "absent or empty, scanning with the remaining sources only",
            file=sys.stderr,
        )
    try:
        findings = scan_repo(root)
    except (subprocess.CalledProcessError, OSError) as exc:
        print(f"secret_scan: git ls-files failed: {exc.__class__.__name__}", file=sys.stderr)
        return 2
    for shown, n, key in findings:
        print(f"{shown}:{n}: {key}")
    if findings:
        print(f"secret_scan: {len(findings)} finding(s)", file=sys.stderr)
        return 1
    print("secret_scan: clean")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
