#!/usr/bin/env python3
"""Markdown report of a nightly full-suite run (scripts/nightly-suite.sh, TS-2).

Usage: nightly_report.py --suite <dir> [--rerun <dir>] --commit <sha> --wall <seconds> --out <file.md> [--partial "<note>"]
                         [--stage-error "<what failed>"] [--incomplete "<what is missing>" ...]
Reads <dir>/results.json written by run_suite.py. A class that failed in the suite and passed when rerun alone is
"flaky"; one that failed again (or was not rerun) is "failing". Exit status: 0 when nothing is failing, 1 otherwise
(also when the results are missing or a stage failed before the suite). The report has the main commit, wall time,
device minutes per role, the result, and the failures with test method and first assertion line (run_suite.py already
filtered those, and the report filters them again: failure_text.py keeps the exception type and FILE:LINE and drops free
assertion text). A `- machine: commit=<sha> result=<PASS|PASS_FLAKY|FAIL|ERROR|INCOMPLETE> partial=<0|1>` line is for
run_suite.py --preview nightly (latest_green). No hosts, names or library data: roles only, never serials.
"""
import argparse, json, pathlib, re, sys, time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import failure_text


def load(path):
    try:
        return json.loads((pathlib.Path(path) / 'results.json').read_text())
    except (OSError, ValueError):
        return None


def passed(record):
    return record['result'].startswith('OK') or record['result'].startswith('SKIP')


def classify(suite, rerun):
    """(failing, flaky): {class: record that explains it}. Failing uses the rerun's record when there is one."""
    failing, flaky = {}, {}
    for cls, rec in sorted(suite.items()):
        if passed(rec):
            continue
        again = (rerun or {}).get(cls)
        if again is not None and passed(again):
            flaky[cls] = rec
        else:
            failing[cls] = again or rec
    return failing, flaky


def device_minutes(*runs):
    minutes = {}
    for run in runs:
        for rec in (run or {}).values():
            secs = rec.get('device_seconds') or rec.get('seconds') or 0
            minutes[rec.get('role', '?')] = minutes.get(rec.get('role', '?'), 0) + secs / 60
    return minutes


def failure_lines(cls, rec):
    out = [f'- `{cls}` ({rec["result"]}, {rec.get("role", "?")})']
    for method, first in rec.get('failures') or [('-', 'no details')]:
        name = re.sub(r'[^\w$.-]', '?', str(method))  # outside the f-string: Python < 3.12 forbids backslashes there
        out.append(f'  - `{name}`: {failure_text.sanitize(first)}')
    return out


MACHINE = re.compile(r'^- machine: commit=([0-9a-f]{7,40}) result=(\w+) partial=([01])$', re.M)


def machine_line(commit, code, partial):
    """The machine-readable line of the report (parsed by latest_green): code is PASS, PASS_FLAKY, FAIL, ERROR or INCOMPLETE."""
    return f'- machine: commit={commit} result={code} partial={1 if partial else 0}'


def latest_green(reports):
    """(date, commit) of the newest full (not --only) nightly report whose result is PASS or PASS_FLAKY (every failure flaky),
    or None. Older reports without the machine line are read from their commit and result lines."""
    for f in sorted(pathlib.Path(reports).glob('????-??-??.md'), reverse=True):
        try:
            text = f.read_text()
        except OSError:
            continue
        m = MACHINE.search(text)
        if m:
            commit, code, partial = m.groups()
            if code in ('PASS', 'PASS_FLAKY') and partial == '0':
                return f.stem, commit
            continue
        c = re.search(r'^- commit: `([0-9a-f]{7,40})`$', text, re.M)
        if c and re.search(r'^- result: \*\*PASS(?: with flaky classes)?\*\*', text, re.M) and 'partial run' not in text:
            return f.stem, c.group(1)
    return None


def render(suite, rerun, commit, wall, partial=None, stage_error=None, day=None, incomplete=()):
    day = day or time.strftime('%Y-%m-%d')
    lines = [f'# Nightly suite {day}', '', f'- commit: `{commit}`', f'- wall time: {wall / 60:.0f} min']
    if partial:
        lines.append(f'- partial run: {partial}')
    if stage_error or suite is None:
        lines += [machine_line(commit, 'ERROR', partial),
                  f'- result: **ERROR**: {stage_error or "the suite wrote no results.json"}', '']
        return '\n'.join(lines) + '\n', 1
    failing, flaky = classify(suite, rerun)
    ok = sum(passed(r) for r in suite.values())
    result = 'PASS' if not failing and not flaky else ('PASS with flaky classes' if not failing else 'FAIL')
    code = 'FAIL' if failing else ('PASS_FLAKY' if flaky else 'PASS')
    if incomplete and not failing:
        result, code = 'INCOMPLETE', 'INCOMPLETE'
    lines.append(machine_line(commit, code, partial))
    lines.append(f'- result: **{result}**: {ok} of {len(suite)} classes passed in the suite; {len(flaky)} flaky '
                 f'(passed when rerun alone), {len(failing)} failing')
    minutes = device_minutes(suite, rerun)
    lines.append('- device minutes: ' + ', '.join(f'{role} {m:.1f}' for role, m in sorted(minutes.items())) +
                 f' (total {sum(minutes.values()):.1f})')
    skipped = sorted(c for c, r in suite.items() if r['result'].startswith('SKIP'))
    if skipped:
        lines.append(f'- skipped (QA server unreachable): {", ".join(skipped)}')
    for note in incomplete:
        lines.append(f'- incomplete: {note}')
    lines.append('')
    if failing:
        lines += ['## Failing (failed again when rerun alone)', '']
        for cls, rec in failing.items(): lines += failure_lines(cls, rec)
        lines.append('')
    if flaky:
        lines += ['## Flaky (failed in the suite, passed when rerun alone)', '']
        for cls, rec in flaky.items(): lines += failure_lines(cls, rec)
        lines.append('')
    return '\n'.join(lines) + '\n', 1 if failing or incomplete else 0


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('--suite'); p.add_argument('--rerun'); p.add_argument('--commit', required=True)
    p.add_argument('--wall', type=float, required=True); p.add_argument('--out', required=True)
    p.add_argument('--partial'); p.add_argument('--stage-error')
    p.add_argument('--incomplete', action='append', default=[], help='a stage hit its time limit or was stopped: what is missing (repeatable)')
    a = p.parse_args(argv)
    text, rc = render(load(a.suite) if a.suite else None, load(a.rerun) if a.rerun else None, a.commit, a.wall,
                      a.partial, a.stage_error, incomplete=a.incomplete)
    out = pathlib.Path(a.out); out.parent.mkdir(parents=True, exist_ok=True); out.write_text(text)
    print(next(l for l in text.splitlines() if l.startswith('- result:')))
    return rc


if __name__ == '__main__':
    sys.exit(main())
