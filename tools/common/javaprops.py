#!/usr/bin/env python3
"""Reader for Java `.properties` files with the same semantics as `java.util.Properties.load`.

This is the single parser used by the secret scan and the device runners (`run_instrumentation.py --qa`), so
they agree with what Gradle (`Properties.load`) reads from `~/.segno-dev.properties`:
`=`, `:` or whitespace as key separator, whitespace around it, `#`/`!` comment lines, backslash line
continuations (leading whitespace of the next line dropped), `\\t \\n \\r \\f \\uXXXX` and `\\x` escapes.
The last definition of a key wins. Files are decoded as UTF-8 (Gradle uses ISO-8859-1; the two only
differ for non-ASCII values).

CLI: javaprops.py [--file PATH] KEY   prints the value; exit 1 (no output) if the key is missing.
PATH defaults to $SEGNO_PROPERTIES, else ~/.segno-dev.properties.
"""
import os
import re
import sys

DEFAULT_FILE = "~/.segno-dev.properties"
_WS = " \t\f"


def _logical_lines(text):
    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    i = 0
    while i < len(lines):
        line = lines[i].lstrip(_WS)
        i += 1
        if not line or line[0] in "#!":
            continue
        while True:
            backslashes = len(line) - len(line.rstrip("\\"))
            if backslashes % 2 == 0 or i >= len(lines):
                break
            line = line[:-1] + lines[i].lstrip(_WS)
            i += 1
        yield line


def _unescape(raw):
    out, i = [], 0
    while i < len(raw):
        c = raw[i]
        if c != "\\" or i + 1 >= len(raw):
            out.append(c)
            i += 1
            continue
        n = raw[i + 1]
        if n == "u" and re.fullmatch(r"[0-9a-fA-F]{4}", raw[i + 2:i + 6]):
            out.append(chr(int(raw[i + 2:i + 6], 16)))
            i += 6
            continue
        out.append({"t": "\t", "n": "\n", "r": "\r", "f": "\f"}.get(n, n))
        i += 2
    return "".join(out)


def parse_text(text):
    props = {}
    for line in _logical_lines(text):
        i = 0
        while i < len(line):
            if line[i] == "\\":
                i += 2
                continue
            if line[i] in "=:" or line[i] in _WS:
                break
            i += 1
        key = line[:i]
        rest = line[i:].lstrip(_WS)
        if rest[:1] in ("=", ":"):
            rest = rest[1:].lstrip(_WS)
        props[_unescape(key)] = _unescape(rest)
    return props


def parse_file(path=DEFAULT_FILE):
    try:
        with open(os.path.expanduser(path), encoding="utf-8", errors="replace") as fh:
            return parse_text(fh.read())
    except OSError:
        return {}


def default_path():
    return os.environ.get("SEGNO_PROPERTIES") or DEFAULT_FILE


def main(argv):
    path = default_path()
    if argv[:1] == ["--file"] and len(argv) >= 2:
        path, argv = argv[1], argv[2:]
    if len(argv) != 1:
        print("usage: javaprops.py [--file PATH] KEY", file=sys.stderr)
        return 2
    props = parse_file(path)
    if argv[0] not in props:
        return 1
    sys.stdout.write(props[argv[0]] + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
