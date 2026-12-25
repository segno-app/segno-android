"""ST-1: exit-path cleanup for the per-card device scripts (tools/<card>/run-device.py).

Those scripts uninstall their isolated test packages in a `finally`, but two exit paths skipped it:
  - SIGTERM / SIGHUP (a with-lock or stage timeout, a closed agent shell): Python's default action ends the process
    without running `finally`, so `io.github.segno_app.android.<card>(.test)` stayed installed;
  - an exception inside that `finally` (an adb call that times out on a stalled emulator, e.g. the HOME key), which skips
    every later line, the uninstalls included.

`guard(TARGET, pkg)` (module level, after the apk_guard call that returned TARGET, before the `try`) turns both signals
into SystemExit so the script's own `finally` runs; the `finally` starts with `cleaning()`, which ignores TERM/HUP/INT (so no signal cuts the restores short); the guard then ignores further signals while cleaning up, and registers an
atexit pass that force-stops and uninstalls `<pkg>.test` and `<pkg>` once more: each step on its own short timeout, each
attempted even if an earlier one failed, never raising. A device that is down cannot be cleaned from here; the pre-suite
package sweep (EM-1) handles what such a run leaves.

Only an isolated `io.github.segno_app.android.<suffix>` package is accepted (never `io.github.segno_app.android`); the
devices.py allowlist refuses anything else as well.
"""
import atexit, re, signal

_ISOLATED = re.compile(r'io\.github\.segno_app\.android\.[a-z0-9_]+')
_PROTECTED = {'io.github.segno_app.android'}  # the owner's app is never uninstalled


def _isolated(pkg):
    return bool(_ISOLATED.fullmatch(pkg or '')) and pkg not in _PROTECTED and not pkg.endswith('.test')


def _ignore_signals():
    for s in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
        signal.signal(s, signal.SIG_IGN)


def cleaning():
    """First statement of a script's `finally`: ignore TERM/HUP/INT so the restores (font scale, battery, settings) and the
    uninstalls that follow cannot be cut short by a late signal (same as run_instrumentation.py's CLEANING)."""
    _ignore_signals()


def _on_signal(signum, _frame):
    _ignore_signals()  # a second signal must not interrupt the cleanup that follows
    raise SystemExit(128 + signum)


def cleanup(target, pkg, timeout=30):
    """Force-stop, then uninstall `<pkg>.test` and `<pkg>`; every step is tried. Returns the failed steps (empty = all ran)."""
    if not _isolated(pkg):
        raise ValueError(f'run_cleanup: refusing a non-isolated package: {pkg!r}')
    failed = []
    for args in (('shell', 'am', 'force-stop', pkg), ('uninstall', pkg + '.test'), ('uninstall', pkg)):
        try:
            r = target.adb(*args, timeout=timeout, check=False)
            rc = getattr(r, 'returncode', 0)
            out = (getattr(r, 'stdout', b'') or b'') + (getattr(r, 'stderr', b'') or b'')
            out = out.decode(errors='replace') if isinstance(out, bytes) else str(out)
            # an absent package is fine; any other non-zero result (device offline, DELETE_FAILED_*) is reported
            if rc and 'Unknown package' not in out and 'DELETE_FAILED_INTERNAL_ERROR' not in out:
                failed.append(f'{" ".join(args[:-1])} {args[-1]}: rc={rc}')
        except Exception as e:  # noqa: BLE001 - best effort: the next step still runs
            failed.append(f'{" ".join(args[:-1])} {args[-1]}: {type(e).__name__}')
    return failed


def guard(target, pkg, timeout=30):
    """Install the signal handlers and the atexit cleanup for `pkg` on `target`. Call once, at module level."""
    if not _isolated(pkg):
        raise SystemExit(f'run_cleanup: refusing a non-isolated package: {pkg!r}')

    def final():
        _ignore_signals()
        for problem in cleanup(target, pkg, timeout):
            print(f'run_cleanup: {problem}')

    signal.signal(signal.SIGTERM, _on_signal)
    if signal.getsignal(signal.SIGHUP) is not signal.SIG_IGN:  # keep a nohup'd run alive
        signal.signal(signal.SIGHUP, _on_signal)
    atexit.register(final)
