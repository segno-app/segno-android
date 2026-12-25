#!/usr/bin/env python3
"""Full non-Auto device suite: every androidTest class with @Test, one locked run_instrumentation call per class.

Usage (isolated APKs built first, see docs/rules/devices.md):
  python3 -I tools/common/run_suite.py --pkg io.github.segno_app.android.<task> [--workers N] [--timeout 540] [--out build/qa/<task>/suite]
    [--only ClassA ClassB ...] [--preview <base-ref>|nightly] [--list]

- --preview <base-ref> (TS-2, reduced suite for preview builds, e.g. the previous prerelease/* branch) runs the union of
    core      the checked-in list tools/common/suite-core.txt (unknown names fail) plus every real-server class (discover_qa);
    changed   androidTest classes added or changed in `git diff <base-ref>...HEAD`;
    covers    for each changed Kotlin file in a main source set of app, core or store (any source set whose name has no
              "test"), and each changed androidTest file: its non-private top-level declarations (class, object, interface,
              fun, val, var, typealias; names of at least 5 characters), and every class whose source names one of them as a
              whole word. A "hub" declaration that more than 10 % of all classes name (SegnoApp, MainActivity,
              PlaybackService, ...) selects nothing by itself: a change there is what the core set is for.
  Each selected class is printed with its reasons. --only narrows a preview to the named classes (intersection).
  Not seen by the rule: non-Kotlin changes (resources, Gradle, assets) and indirect use through helpers.
- --preview nightly: the base is the commit of the newest green full nightly report in $SEGNO_WORK_ROOT/reports/nightly (result
    PASS or PASS with flaky classes only; partial --only reports never count), so a pre build runs only what changed since the
    last green night. No green report (or its commit missing here): exit 2-style message suggesting an explicit ref.
- --list prints the selection (with reasons) and exits without running anything.
- Default --workers: the number of configured device roles (primary plus the configured test roles).

- The class list comes from app/src/androidTest (files with @Test; Aa2*, Auto*, Dhu* and Bat7ServiceStopDeviceTest are Android
  Auto / qaAuto classes and stay out; a class outside io.github.segno_app.android is passed as its FQN).
- A class that changes system settings (an androidTest file other than SystemSettings.kt / SettingsLedger.kt that calls
  `SystemSettings.`, the same rule as tools/common/tests/test_system_settings_guard.py) runs under `device:settings-test` with
  --system-settings; every other class under `device:any-test`, which may hand out primary.
- Every configured role is a normal worker: `device:any-test` hands out the least recently used free, reachable
  one of secondary, tertiary, quaternary and primary, so the default (one worker per configured role) uses them all. Settings classes never reach primary.
- Settings classes go only to test roles that SystemSettings.kt (`testRoles`) accepts: a configured role it does not list
  (quaternary until the androidTest side adds it) is left out via `device:any-of:<roles>`, with a note on stdout.
- QA-server classes (an androidTest class that signs in to QA-Segno: `SegnoQa.signIn(`, e.g. Gp1QaGaplessDeviceTest) are
  routed to a role that can reach it and run with `run_instrumentation.py --qa`
  (the login read at run time). At the start each configured, reachable role is probed once
  (each under that role's lock, a short `nc -z` connect; a busy role is retried for ~30 s, then counted unknown) with a TCP connect from the device to the QA host:port read at runtime from ~/.segno-dev.properties (key segno.qa.url,
  never printed); a QA class then runs under `device:any-of:<those roles>`. If no role can reach it, the class runs anyway on any
  role but a pass is then reported as "skipped: QA server unreachable" and not counted as OK (a FAIL/ERROR stays a failure and makes the exit code 1; a probe that could not tell, e.g. no nc on the device, relabels nothing).
- Preflight (EM-1, before the first class; --no-preflight skips it): `scripts/emulator-watchdog.sh --once --no-wait` kicks a restart of a down
  dev-host emulator (tertiary/quaternary, bounded, see tools/common/emulator_watchdog.py); then every configured role gets one
  `SEGNO_LOCK_NOWAIT=1 scripts/with-lock.sh device:<role> package_sweep.py --all-stray`, which uninstalls stray isolated
  io.github.segno_app.android.<suffix>[.test] packages on the test roles (never io.github.segno_app.android, never primary). A role whose lock is held by
  someone else (a live test) is skipped and named. Lines start with `PREFLIGHT`; <out>/preflight.txt has them too.
- Each run is `scripts/with-lock.sh <lock> python3 -I tools/common/run_instrumentation.py ...` (apk_guard, isolated package,
  uninstall and leftover check live there); apart from the preflight sweep this script itself touches no device.
- Output: <out>/<Class>.txt per class, one summary line per class on stdout, `SUMMARY n ok / total` last (followed by
  "(k skipped: QA server unreachable: ...)" when any), and <out>/summary.txt. For each failing class the summary also lists
  the failing test methods with the first assertion line from build/qa/<Class>-<role>.log (or the runner's error when there
  is no log, e.g. a timeout), as a privacy-filtered line (failure_text.py: exception type, FILE:LINE, message only when it is just numbers/ids; QA host and IP
  addresses scrubbed). <out>/results.json has the same per class (result, role, seconds, device_seconds, failures) for
  scripts/nightly-suite.sh and is rewritten after every finished class; on SIGTERM no new class starts, the running ones are
  cleaned up by their runners, the summary is written and the exit code is 143. Exit code 0 only when every class passed or was
  skipped as QA-unreachable. Classes are listed as they finish; workers share the Mac, so a very loaded host can
  make a class fail by timing: rerun a failing class alone before calling it a regression.
"""
import argparse, json, os, pathlib, re, signal, subprocess, sys, threading, time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import devices, failure_text, nightly_report, paths

ROOT = pathlib.Path(__file__).resolve().parents[2]
ANDROID_TEST = 'app/src/androidTest'
# Android Auto / qaAuto classes: they need a -Psegno.qaAuto=true build and run in the Android Auto / qaAuto pass, not in this
# plain suite. Bat7ServiceStopDeviceTest presses the media button, whose receiver is enabled only in qaAuto test builds
# (app/build.gradle.kts, git history: BAT-7 report), so on a plain package it fails by design.
EXCLUDED = re.compile(r'(Aa2|Auto|Dhu|Bat7ServiceStopDeviceTest$)')
# A test method's annotation at the start of a line; a mention of @Test in a comment does not make a test class.
TEST_ANNOTATION = re.compile(r'^\s*@Test\b', re.M)
HELPERS = {'SystemSettings.kt', 'SettingsLedger.kt'}
QA_LOGIN = re.compile(r'\bSegnoQa\.signIn\(')   # signs in to QA-Segno (SegnoQa.kt; segno.qa.* passed at run time)
SKIP_QA = 'SKIP qa-unreachable'
SECONDARY_ONLY = {'Ca3NearFullDeviceTest'}   # fills the disk of the secondary test emulator; it fails loudly on any other role


CORE_FILE = ROOT / 'tools/common/suite-core.txt'
SOURCE_MODULES = ('app', 'core', 'store')
HUB_SHARE = 0.10      # a declaration named by more than this share of all classes is a hub (selects nothing by itself)
MIN_NAME = 5          # shorter top-level names (`icon`, `mix`, `TAG`) match too much by accident
DECL = re.compile(r'^(?:@[\w.]+(?:\([^)\n]*\))?\s+)*((?:(?:public|internal|private|protected|data|sealed|enum|abstract|open|inline|'
                  r'value|annotation|const|suspend|tailrec|operator|infix|external|expect|actual|lateinit)\s+)*)'
                  r'(?:fun\s+interface|class|object|interface|fun|val|var|typealias)\s+(?:<[^>\n]*>\s*)?(?:[\w.<>?*, ]+?\.)?(\w+)', re.M)


def class_sources(root=ROOT):
    """{class name (as discover() names it): source text} for the androidTest classes with @Test (Auto classes excluded)."""
    sources = {}
    for f in sorted((root / ANDROID_TEST).rglob('*.kt')):
        text = f.read_text()
        if not TEST_ANNOTATION.search(text) or EXCLUDED.match(f.stem):
            continue
        package = (re.search(r'^package\s+([\w.]+)', text, re.M) or [None, 'io.github.segno_app.android'])[1]
        sources[f.stem if package == 'io.github.segno_app.android' else f'{package}.{f.stem}'] = text
    return sources


def top_level_names(text):
    """Non-private top-level declaration names of a Kotlin file (column 0 only, so members and locals are not taken)."""
    return {m.group(2) for m in DECL.finditer(text) if 'private' not in m.group(1).split()}


def read_core(classes, path=CORE_FILE):
    """Class names from the core file (comments and blank lines ignored). Unknown names fail loudly."""
    names = [l.split('#', 1)[0].strip() for l in path.read_text().splitlines()]
    names = [n for n in names if n]
    unknown = [n for n in names if n not in classes]
    if unknown:
        sys.exit(f'run_suite: unknown class(es) in {path.name}: {", ".join(unknown)}')
    return names


def changed_files(base, root=ROOT):
    """Files added, copied, modified or renamed (new path) in `git diff <base>...HEAD`. A bad ref fails loudly."""
    r = subprocess.run(['git', 'diff', '--name-only', '--diff-filter=ACMR', f'{base}...HEAD'], cwd=root, capture_output=True, text=True)
    if r.returncode:
        sys.exit(f'run_suite: git diff {base}...HEAD failed: {r.stderr.strip()}')
    return [l for l in r.stdout.splitlines() if l]


def is_main_source(path):
    parts = path.split('/')
    return (path.endswith('.kt') and len(parts) > 3 and parts[0] in SOURCE_MODULES and parts[1] == 'src'
            and 'test' not in parts[2].lower())


def preview_selection(base, root=ROOT, files=None, core_file=None):
    """{class: [reasons]} in discovery order: core, changed, covers <File.kt> (see the module docstring)."""
    sources = class_sources(root)
    classes = list(sources)
    reasons = {c: [] for c in classes}
    qa = discover_qa(root)
    for c in read_core(classes, core_file or root / 'tools/common/suite-core.txt'):
        reasons[c].append('core')
    for c in qa:
        if 'core' not in reasons[c]: reasons[c].append('core')
    files = changed_files(base, root) if files is None else files
    stems = {c.rsplit('.', 1)[-1]: c for c in classes}
    touched = []
    for f in files:
        if not f.endswith('.kt'):
            continue
        if f.startswith(ANDROID_TEST + '/'):
            stem = pathlib.Path(f).stem
            if stem in stems: reasons[stems[stem]].append('changed')
            touched.append(f)
        elif is_main_source(f):
            touched.append(f)
    names = {}
    for f in touched:
        path = root / f
        if path.exists():
            names[f] = {n for n in top_level_names(path.read_text()) if len(n) >= MIN_NAME}
    users = {}
    for n in set().union(*names.values()) if names else ():
        word = re.compile(r'\b' + re.escape(n) + r'\b')
        users[n] = {c for c, text in sources.items() if word.search(text)}
    hub = HUB_SHARE * len(classes)
    for f, declared in names.items():
        own = pathlib.Path(f).stem
        for n in declared:
            if len(users[n]) > hub: continue
            for c in users[n]:
                if c.rsplit('.', 1)[-1] == own: continue
                reason = f'covers {pathlib.Path(f).name}'
                if reason not in reasons[c]: reasons[c].append(reason)
    return {c: r for c, r in reasons.items() if r}


def describe_reasons(r, limit=3):
    covers = [x for x in r if x.startswith('covers ')]
    rest = [x for x in r if not x.startswith('covers ')]
    if len(covers) > limit:
        covers = covers[:limit] + [f'+{len(covers) - limit} more']
    return ', '.join(rest + covers)


FAILURE_HEAD = re.compile(r'^\d+\) (\w+)\(([\w.$]+)\)\s*$')


def scrub(line, qa_host=None):
    """A runner line safe for a summary or report: no QA host, no IP address, at most 200 characters."""
    return failure_text.scrub(line, qa_host)


def failure_details(log_text, runner_text='', qa_host=None):
    """[(method, safe failure line)] from a full instrumentation log. The line is failure_text.redact: exception type, the
    message only when it is clearly numbers/ids, and the FILE:LINE of the first test frame (no library data, see
    failure_text.py). Without failures listed there (crash, timeout, no log): one ('-', reason) entry from the log's shortMsg
    (redacted the same way) or the runner's own error line."""
    out, lines = [], log_text.splitlines() if log_text else []
    heads = [i for i, l in enumerate(lines) if FAILURE_HEAD.match(l)]
    for n, i in enumerate(heads):
        block = lines[i + 1:heads[n + 1] if n + 1 < len(heads) else len(lines)]
        first = next((x for x in block if x.strip()), '')
        out.append((FAILURE_HEAD.match(lines[i]).group(1), failure_text.redact(first, failure_text.first_test_frame(block), qa_host)))
    if out:
        return out
    for l in lines:
        if 'shortMsg=' in l:
            return [('-', failure_text.redact(l.split('shortMsg=', 1)[1], '', qa_host))]
    for l in runner_text.splitlines():
        if l.startswith(('run failed:', 'apk_guard:', 'devices:', 'with-lock:', 'leftover', 'cleanup')) and 'using device role' not in l:
            return [('-', scrub(l, qa_host))]
    return [('-', 'no instrumentation log and no runner error; see the class output file')]


def device_seconds(text):
    """Device time of a run: the last `[  12.3s]` step of run_instrumentation (lock waiting excluded), else None."""
    steps = re.findall(r'^\[\s*([\d.]+)s\]', text, re.M)
    return float(steps[-1]) if steps else None


def configured_role_count():
    try:
        return 1 + len(devices.configured_test_roles())
    except devices.DeviceError as e:
        sys.exit(f'run_suite: {e}')


def discover(root=ROOT):
    """(all classes, settings-gated classes) from the androidTest sources; names are simple, or FQN outside io.github.segno_app.android."""
    classes, gated = [], set()
    for f in sorted((root / ANDROID_TEST).rglob('*.kt')):
        text = f.read_text()
        if not TEST_ANNOTATION.search(text) or EXCLUDED.match(f.stem):
            continue
        package = (re.search(r'^package\s+([\w.]+)', text, re.M) or [None, 'io.github.segno_app.android'])[1]
        name = f.stem if package == 'io.github.segno_app.android' else f'{package}.{f.stem}'
        classes.append(name)
        if f.name not in HELPERS and 'SystemSettings.' in text:
            gated.add(name)
    return classes, gated


def discover_qa(root=ROOT):
    """Names (as in discover()) of the classes that sign in to the real QA server."""
    names = set()
    for f in sorted((root / ANDROID_TEST).rglob('*.kt')):
        text = f.read_text()
        if not TEST_ANNOTATION.search(text) or EXCLUDED.match(f.stem) or not QA_LOGIN.search(text):
            continue
        package = (re.search(r'^package\s+([\w.]+)', text, re.M) or [None, 'io.github.segno_app.android'])[1]
        names.add(f.stem if package == 'io.github.segno_app.android' else f'{package}.{f.stem}')
    return names


def probe_role_locked(role, attempts=6, wait=5):
    """One QA probe of `role`, run under that role's device lock (short: one nc connect). 'yes' / 'no' / 'unknown' (probe cannot
    tell, or the lock stayed busy) / 'down' / 'none' (no QA configured). Prints nothing."""
    cmd = f'source scripts/lib/env.sh && SEGNO_LOCK_NOWAIT=1 scripts/with-lock.sh device:{role} python3 -I tools/common/devices.py qa-probe {role}'
    for attempt in range(attempts):
        rc = subprocess.run(['bash', '-c', cmd], cwd=ROOT, capture_output=True, text=True).returncode
        if rc != 75:   # 75 = lock busy: another agent is using the role, try again shortly
            return {0: 'yes', 1: 'no', 2: 'none', 4: 'down'}.get(rc, 'unknown')
        if attempt + 1 < attempts: time.sleep(wait)
    return 'unknown'


def probe_qa_roles(probe=probe_role_locked):
    """(roles that reach the QA server, QA configured, roles whose probe could not tell). One probe per configured role, each under
    the role's lock. Nothing here prints a host, address or credential."""
    if devices.qa_endpoint() is None:
        return [], False, []
    roles, unknown = [], []
    for role in devices.ROLES:
        try:
            devices.resolve(role)
        except devices.DeviceError:
            continue
        result = probe(role)
        if result == 'yes': roles.append(role)
        elif result == 'unknown': unknown.append(role)
    return roles, True, unknown


def run_watchdog(timeout=150):
    """`emulator-watchdog.sh --once --no-wait`: kick a restart, never wait for boot or for a busy watchdog (short budget): (rc,
    its output lines). Never raises; a failure is reported, the suite goes on."""
    try:
        r = subprocess.run(['bash', 'scripts/emulator-watchdog.sh', '--once', '--no-wait'], cwd=ROOT, capture_output=True, text=True,
                           timeout=timeout)
        return r.returncode, [l for l in (r.stdout + r.stderr).splitlines() if l.strip()]
    except subprocess.TimeoutExpired:
        return 3, ['emulator-watchdog: preflight budget used up; the suite goes on']
    except (subprocess.SubprocessError, OSError) as e:
        return 3, [f'emulator-watchdog: could not run ({type(e).__name__})']


def sweep_role_locked(role, timeout=300):
    """One --all-stray sweep of `role` under its lock, without waiting: ('held' | 'clean' | 'removed' | 'down' | 'error', line)."""
    cmd = (f'source scripts/lib/env.sh && SEGNO_LOCK_NOWAIT=1 scripts/with-lock.sh device:{role} '
           f'python3 -I tools/common/package_sweep.py --all-stray')
    try:
        proc = subprocess.Popen(['bash', '-c', cmd], cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                start_new_session=True)
    except OSError as e:
        return 'error', f'{role}: sweep could not run ({type(e).__name__})'
    try:
        out, err = proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(proc.pid, signal.SIGTERM)   # the whole group: with-lock + sweep, so the role lock is released
        except OSError:
            pass
        proc.communicate()
        return 'error', f'{role}: sweep timed out'
    r = subprocess.CompletedProcess(proc.args, proc.returncode, out, err)
    sweep = [l for l in r.stdout.splitlines() if l.startswith('sweep:')]
    if r.returncode == 75:
        return 'held', f'{role}: lock held by another run (a live test); not swept'
    line = '; '.join(l[len('sweep: '):] for l in sweep) or f'{role}: sweep failed (rc={r.returncode})'
    if r.returncode == 3: return 'down', line
    if r.returncode != 0: return 'error', line
    return ('removed' if any(l.startswith('sweep: removed') for l in sweep) else 'clean'), line


def preflight_cleanup(sweep=sweep_role_locked):
    """Sweep every configured role (the suite may use any of them). [(role, status, line)]."""
    out = []
    for role in devices.ROLES:
        try:
            devices.resolve(role)
        except devices.DeviceError:
            continue
        if role == devices.PRIMARY:   # the owner uses primary by hand without a lock: a free lock proves nothing
            out.append((role, 'skipped', f'{role}: never swept (the owner\'s device)'))
            continue
        status, line = sweep(role)
        out.append((role, status, line))
    return out


def preflight(watchdog=run_watchdog, sweep=sweep_role_locked, emit=print):
    """Watchdog pass, then the stray-package sweep. Returns the PREFLIGHT lines (also emitted)."""
    lines = []
    rc, wlines = watchdog()
    lines += [f'PREFLIGHT watchdog: {l}' for l in wlines]
    lines.append(f'PREFLIGHT watchdog: ' + ('all dev-host emulators up' if rc == 0 else f'not all up (rc={rc}); down roles are skipped'))
    for role, status, line in preflight_cleanup(sweep):
        lines.append(f'PREFLIGHT cleanup {status}: {line}')
    for l in lines: emit(l, flush=True) if emit is print else emit(l)
    return lines


def result_of(text, returncode, qa_down):
    """'OK n' / 'FAIL f/n' / 'ERROR rc=..' from a run's output. Only an OK of a QA class that no role could serve is relabelled
    SKIP_QA (it cannot have exercised the server); a FAIL or ERROR is never hidden."""
    ok = re.search(r'OK \((\d+) tests?\)', text); fail = re.search(r'Tests run: (\d+),\s+Failures: (\d+)', text)
    res = f'OK {ok.group(1)}' if ok and returncode == 0 else (f'FAIL {fail.group(2)}/{fail.group(1)}' if fail else f'ERROR rc={returncode}')
    return SKIP_QA if qa_down and res.startswith('OK') else res


def device_settings_roles(root=ROOT):
    """Test roles that the device side (SystemSettings.kt `testRoles`) accepts for settings changes. A role missing there
    would make every gated test skip, which the runner reports as a failure, so run_suite keeps settings classes off it."""
    text = (root / ANDROID_TEST / 'kotlin/io/github/segno_app/android/SystemSettings.kt').read_text()
    m = re.search(r'testRoles\s*=\s*setOf\(([^)]*)\)', text)
    named = set(re.findall(r'"(\w+)"', m.group(1))) if m else set()
    return [r for r in devices.TEST_ROLES if r in named]


def settings_lock(configured, accepted):
    """`device:settings-test`, or `device:any-of:<roles>` when a configured test role is not accepted by SystemSettings.kt
    (TS-2: quaternary until the androidTest side lists it). None when no configured role is accepted."""
    usable = [r for r in configured if r in accepted]
    if usable == list(configured):
        return 'device:settings-test'
    return f'device:any-of:{",".join(usable)}' if usable else None


def lock_for(cls, gated, qa, qa_roles, settings_normal='device:settings-test', settings_roles=None):
    """(lock name, qa_unreachable) for a class. Settings classes: test roles only (settings_normal, and among QA roles only
    settings_roles when given). QA classes: only roles that reach the QA server; with none they run on the normal lock anyway
    and are reported as skipped."""
    if cls in SECONDARY_ONLY:
        return 'device:secondary', False
    settings = cls in gated
    normal = settings_normal if settings else 'device:any-test'
    if cls not in qa:
        return normal, False
    roles = [r for r in qa_roles if not (settings and (r == devices.PRIMARY or (settings_roles is not None and r not in settings_roles)))]
    return (f'device:any-of:{",".join(roles)}', False) if roles else (normal, True)


def nightly_base(root=ROOT, reports=None):
    """(commit, label) of the newest green full nightly (--preview nightly); exits with a clear message when there is none."""
    reports = reports or paths.work_root() / 'reports' / 'nightly'
    found = nightly_report.latest_green(reports)
    if found is None:
        sys.exit(f'run_suite: --preview nightly: no green nightly report (result PASS, or only flaky failures) in {reports}; '
                 f'pass an explicit base ref instead, e.g. --preview prerelease/<previous> or --preview origin/main')
    day, commit = found
    if subprocess.run(['git', 'cat-file', '-e', f'{commit}^{{commit}}'], cwd=root, capture_output=True).returncode:
        sys.exit(f'run_suite: --preview nightly: the commit of the {day} nightly is not in this repository (fetch it, or pass an explicit base ref)')
    return commit, f'nightly {day} ({commit[:10]})'


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--pkg', required=True, help='isolated test package, io.github.segno_app.android.<suffix>')
    parser.add_argument('--workers', type=int, default=None, help='default: one per configured device role')
    parser.add_argument('--timeout', type=int, default=540, help='per class, seconds (<= 600)')
    parser.add_argument('--out', default=None, help='default: build/qa/<suffix>/suite')
    parser.add_argument('--only', nargs='*', default=None, help='run just these classes (simple names); with --preview: the intersection')
    parser.add_argument('--preview', metavar='BASE_REF', default=None, help='reduced suite: core + changed + covering classes since BASE_REF')
    parser.add_argument('--list', action='store_true', help='print the selection with reasons and exit (runs nothing)')
    parser.add_argument('--no-preflight', action='store_true', help='skip the emulator watchdog pass and the stray-package sweep')
    args = parser.parse_args(argv)
    if not args.pkg.startswith('io.github.segno_app.android.'):
        sys.exit('run_suite: --pkg must be an isolated io.github.segno_app.android.<suffix> package')
    classes, gated = discover()
    if args.only is not None:
        unknown = [c for c in args.only if c not in classes]
        if unknown:
            print(f'run_suite: unknown class(es) {unknown}', file=sys.stderr); sys.exit(2)
    why = {c: ['all'] for c in classes}
    if args.preview:
        total = len(classes)
        base, label = args.preview, args.preview
        if args.preview == 'nightly':
            base, label = nightly_base()
        why = preview_selection(base)
        counts = {k: sum(any(x.startswith(k) for x in r) for r in why.values()) for k in ('core', 'changed', 'covers')}
        print(f'PREVIEW {len(why)} of {total} classes since {label} (core {counts["core"]}, changed {counts["changed"]}, '
              f'covers {counts["covers"]}; a class can have several reasons)', flush=True)
    selected = [c for c in classes if c in why]
    if args.only is not None:
        selected = [c for c in args.only if c in why]
        dropped = [c for c in args.only if c not in why]
        if dropped: print(f'--only: not in the preview selection, left out: {", ".join(dropped)}', flush=True)
    classes = selected
    if args.list:
        for c in classes: print(f'{c:45s} {describe_reasons(why[c])}')
        print(f'LIST {len(classes)} classes')
        return 0
    if args.workers is None: args.workers = configured_role_count()
    out = ROOT / (args.out or f'build/qa/{args.pkg.rsplit(".", 1)[1]}/suite'); out.mkdir(parents=True, exist_ok=True)
    if not args.no_preflight:
        (out / 'preflight.txt').write_text('\n'.join(preflight()) + '\n')
    endpoint = devices.qa_endpoint()
    qa_host = endpoint[0] if endpoint else None
    records = {}
    queue, lock, results, lines, qa_skipped = list(classes), threading.Lock(), {}, [], []
    qa = discover_qa() & set(classes)
    qa_roles, qa_unknown = [], []
    try:
        configured = devices.configured_test_roles()
    except devices.DeviceError as e:
        sys.exit(f'run_suite: {e}')
    accepted = device_settings_roles()
    settings_normal = settings_lock(configured, accepted)
    if any(c in gated for c in classes):
        if settings_normal is None:
            sys.exit('run_suite: no configured test role is accepted by SystemSettings.kt for settings-changing classes')
        if settings_normal != 'device:settings-test':
            print(f'settings classes on {settings_normal[len("device:any-of:"):]} only: SystemSettings.kt does not accept '
                  f'{", ".join(r for r in configured if r not in accepted)}', flush=True)
    if qa:
        qa_roles, configured, qa_unknown = probe_qa_roles()
        print(f'QA server: {len(qa)} class(es); reachable from role(s): {", ".join(qa_roles) or "none"}' + ('' if configured else ' (not configured)')
              + (f'; probe could not tell on: {", ".join(qa_unknown)}' if qa_unknown else ''), flush=True)

    def write_results():   # called under `lock`: results.json is rewritten after every finished class (atomic), so a timeout keeps them
        tmp = out / 'results.json.tmp'
        tmp.write_text(json.dumps(records, indent=1, sort_keys=True) + '\n'); tmp.replace(out / 'results.json')

    stopping = []

    def on_term(signum, frame):   # a stage timeout: start nothing new; the running classes get the same TERM from the process group,
        stopping.append(signum)   # clean up their devices (run_instrumentation) and finish; then the summary is written below.
        # No lock here: the handler can interrupt the main thread while it holds `lock` (non-reentrant); workers check `stopping`.

    if threading.current_thread() is threading.main_thread():
        signal.signal(signal.SIGTERM, on_term); signal.signal(signal.SIGHUP, on_term)

    def worker():
        while True:
            with lock:
                if stopping or not queue: return
                c = queue.pop(0)
            settings = c in gated
            lock_name, qa_down = lock_for(c, gated, qa, qa_roles, settings_normal, accepted)
            qa_down = qa_down and not qa_unknown   # a probe that could not tell is not evidence of "unreachable"
            cmd = f'source scripts/lib/env.sh && scripts/with-lock.sh {lock_name} python3 -I tools/common/run_instrumentation.py ' \
                  f'--pkg {args.pkg} --class {c} --timeout {args.timeout}' + (' --system-settings' if settings else '') + \
                  (' --qa' if c in qa else '')
            started = time.time()
            r = subprocess.run(['bash', '-c', cmd], cwd=ROOT, capture_output=True, text=True)
            text = r.stdout + r.stderr
            (out / f'{c}.txt').write_text(text)
            role = (re.search(r'using device role (\w+)', text) or [None, lock_name[len('device:'):] if lock_name.startswith('device:') and lock_name[len('device:'):] in devices.ROLES else '?'])[1]
            res = result_of(text, r.returncode, qa_down)
            seconds = time.time() - started
            line = f'{c:45s} {res:14s} {role:10s} {seconds:5.0f}s'
            record = {'result': res, 'role': role, 'seconds': round(seconds), 'device_seconds': device_seconds(text), 'failures': []}
            if not res.startswith('OK') and res != SKIP_QA:
                log = ROOT / 'build/qa' / f'{c.rsplit(".", 1)[-1]}-{role}.log'
                fresh = log.exists() and log.stat().st_mtime >= started - 1   # a log of an earlier run says nothing about this one
                record['failures'] = failure_details(log.read_text(errors='replace') if fresh else '', text, qa_host)
            with lock:
                records[c] = record
                write_results()
                results[c] = res; lines.append(line); print(line, flush=True)
                if res == SKIP_QA: qa_skipped.append(c)

    threads = [threading.Thread(target=worker) for _ in range(max(1, args.workers))]
    for t in threads: t.start()
    for t in threads: t.join()
    passed = sum(r.startswith('OK') for r in results.values())
    summary = f'SUMMARY {passed} ok / {len(results)}' + (f' ({len(qa_skipped)} skipped: QA server unreachable: {", ".join(sorted(qa_skipped))})' if qa_skipped else '')
    details = []
    for c in sorted(records):
        for method, first in records[c]['failures']:
            details.append(f'  {c} ({records[c]["role"]}) {method}: {first}')
    if details:
        details = ['FAILURES (method: first assertion line)'] + details
        print('\n'.join(details), flush=True)
    print(summary, flush=True)
    (out / 'summary.txt').write_text('\n'.join(lines + details + [summary]) + '\n')
    with lock: write_results()
    if stopping:
        print(f'run_suite: stopped by signal {stopping[0]}; {len(results)} of {len(classes)} classes finished', flush=True)
        return 143
    return 0 if passed + len(qa_skipped) == len(results) else 1


if __name__ == '__main__':
    sys.exit(main())
