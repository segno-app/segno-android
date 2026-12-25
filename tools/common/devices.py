"""Named device roles for device tests (mirror of scripts/lib/devices.sh).

A device is identified by (adb server, serial), never by serial alone: two emulators on two adb servers can report
the same serial.

  primary    the owner's Android Auto emulator (default: the inherited adb server, emulator-5556; the only one with the
             DHU). Android Auto tests have priority (`device:primary`); normal tests run here too.
             NEVER any system-settings change; io.github.segno_app.android may be installed over here only (see apk_guard).
  secondary  test emulator for every non-Auto device test (system-settings changes allowed, with the record/restore gate).
  tertiary   second test emulator; unconfigured until `segno.emu.tertiary` is set.
  quaternary third test emulator (TS-2); no fallback: unconfigured (and skipped) until `segno.emu.quaternary` is set.
  any-test   (with-lock.sh / resolve only) every configured role is a normal worker (primary as well
             as the others): with-lock.sh takes the least recently used one with a free lock whose adb get-state is
             `device`. Android Auto tests still wait on primary's own lock (`device:primary`). `device:any-of:<r,r>` is the same
             restricted to the listed roles. settings-test = any-test over the test roles (secondary/tertiary/quaternary) only
             (never primary).

Configuration, one value per role: `<adb server>/<serial>`, e.g. `tcp:<host>:5037/<serial>`. A value that is only a
serial, or `local/<serial>`, means the default adb server (the one in the environment, resolved once). Source, in order:
$SEGNO_EMU_PRIMARY / $SEGNO_EMU_SECONDARY / $SEGNO_EMU_TERTIARY / $SEGNO_EMU_QUATERNARY, then the keys
`segno.emu.primary|secondary|tertiary|quaternary` in the
Java properties file $SEGNO_PROPERTIES (default ~/.segno-dev.properties, read with javaprops.py like Gradle).
Primary absent: default server / emulator-5556. The test roles have no fallback. Values are never printed.

The helper only chooses the environment/arguments of each adb invocation. It never starts, stops or reconfigures any adb
server. Select a role with the `target` argument or $SEGNO_DEVICE_TARGET (`scripts/with-lock.sh device:<role>` sets it).

Safety model (Target.adb / Target.popen):
  * The server and serial are frozen at resolve(): the child env always carries exactly that server (ADB_SERVER_SOCKET set,
    or removed when the adb default is in use) and `-s serial`. Caller transport options (-s -H -P -L -d -e, ADB_SERVER_SOCKET in env=)
    are rejected.
  * Output is always captured and the server address is scrubbed before it is returned or raised.
  * `adb shell` commands must be one plain command from a known list (no sh -c, quotes, ; & | < > $ ` \\ ( ) { }); they are
    parsed (options such as `settings --user 0 put`), so settings changes on primary and destructive actions on
    io.github.segno_app.android is recognised. Anything else is refused: run one plain command per adb call.
"""
import os
import pathlib
import re
import subprocess
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import javaprops  # noqa: E402  (same parser as Gradle/Properties.load)

PRIMARY, SECONDARY, TERTIARY, QUATERNARY = 'primary', 'secondary', 'tertiary', 'quaternary'
ROLES = (PRIMARY, SECONDARY, TERTIARY, QUATERNARY)
ANY_TEST = 'any-test'
TEST_ROLES = (SECONDARY, TERTIARY, QUATERNARY)   # keep in sync with system_settings.TEST_ROLES and scripts/lib/devices.sh
PRIMARY_SERIAL = 'emulator-5556'
PROTECTED = frozenset({'io.github.segno_app.android'})  # keep in sync with apk_guard.PROTECTED
_SOCKET = re.compile(r'tcp:[A-Za-z0-9.\-]+:\d{1,5}')
_SERIAL = re.compile(r'[A-Za-z0-9._:\-]+')


def role_key(role):
    return f'segno.emu.{role}'


def role_env(role):
    return f'SEGNO_EMU_{role.upper()}'


class DeviceError(Exception):
    """Unknown/unconfigured target or a refused adb command. Messages never contain the adb server address."""


def properties_path():
    return pathlib.Path(os.path.expanduser(javaprops.default_path()))


def _prop(key):
    return javaprops.parse_file(str(properties_path())).get(key, '').strip() or None


class Spec:
    """Configured location of a role: server None = the default adb server."""
    __slots__ = ('server', 'serial')

    def __init__(self, server, serial):
        self.server, self.serial = server, serial


def parse_spec(role, value):
    """`<adb server>/<serial>` | `local/<serial>` | `<serial>` -> Spec. Errors never contain the value."""
    value = value.strip()
    if '/' in value:
        server, serial = value.rsplit('/', 1)
    elif value.startswith('tcp:'):
        raise DeviceError(f'{role}: the configured device needs a serial (<adb server>/<serial>)')
    else:
        server, serial = '', value
    server = server.strip()
    if server in ('', 'local'):
        server = None
    elif not _SOCKET.fullmatch(server):
        raise DeviceError(f'{role}: the adb server must be tcp:<host>:<port> or local (format <adb server>/<serial>)')
    if not _SERIAL.fullmatch(serial):
        raise DeviceError(f'{role}: not a valid adb serial')
    return Spec(server, serial)


def role_spec(role):
    """Spec of a role, or None when unconfigured (see the module docstring for sources and fallbacks)."""
    if role not in ROLES:
        raise DeviceError(f'unknown device role {role!r}; known: {", ".join(ROLES)}, {ANY_TEST}')
    value = os.environ.get(role_env(role), '').strip() or _prop(role_key(role))
    if value:
        return parse_spec(role, value)
    if role == PRIMARY:
        return Spec(None, PRIMARY_SERIAL)
    return None


def configured_test_roles():
    """Test roles (secondary, tertiary, quaternary) that are configured, in preference order. An INVALID configuration raises
    DeviceError (it must never look like 'unconfigured', or any-test would fall back to primary)."""
    return [role for role in TEST_ROLES if role_spec(role) is not None]


def probe_state(target, timeout=5):
    """'up' when `adb get-state` answers `device` within `timeout` seconds, 'down' when adb ran and the device/server did not
    answer (offline, timeout), 'error' when the probe itself could not run (adb not on PATH, ...)."""
    try:
        r = target.adb('get-state', timeout=timeout, text=True)
    except subprocess.TimeoutExpired:
        return 'down'
    except (subprocess.SubprocessError, OSError):
        return 'error'
    return 'up' if r.returncode == 0 and r.stdout.strip() == 'device' else 'down'


def is_reachable(target, timeout=5):
    """True when the target is up (see probe_state)."""
    return probe_state(target, timeout) == 'up'


QA_URL_KEY = 'segno.qa.url'   # QA-Segno
HOST_RE = r'[A-Za-z0-9][A-Za-z0-9.\-]*'   # starts alphanumeric: never an nc option such as -l


def qa_endpoint():
    """(host, port) of the QA server (QA-Segno) from the properties file (key segno.qa.url), or None when absent/unusable. Read at
    runtime; callers must never print it."""
    from urllib.parse import urlsplit
    url = _prop(QA_URL_KEY)
    if not url:
        return None
    try:
        parts = urlsplit(url)
        host, port = parts.hostname, parts.port or {'http': 80, 'https': 443}.get(parts.scheme)
    except ValueError:
        return None
    return (host, port) if host and port and re.fullmatch(HOST_RE, host) else None


def qa_reachable(target, connect_timeout=5):
    """True/False: can the DEVICE open a TCP connection to the QA host:port (`nc -z` run on the device)? None when unknown: no QA
    server configured, or `nc` missing on the device (rc 127). Read-only; prints nothing and the host/port appear only in the adb
    command line."""
    endpoint = qa_endpoint()
    if endpoint is None:
        return None
    try:
        r = target.adb('shell', 'nc', '-z', '-w', str(connect_timeout), endpoint[0], str(endpoint[1]), timeout=connect_timeout + 15, text=True)
    except (subprocess.SubprocessError, OSError):
        return False
    if r.returncode == 127:   # no nc on this device: unknown, not unreachable
        return None
    return r.returncode == 0


class Target:
    """A resolved device: (server, serial), frozen. `server` is None for the default adb server."""
    __slots__ = ('name', 'serial', 'server', 'allow_settings')

    def __init__(self, name, serial, server, allow_settings=False):
        self.name, self.serial, self.server, self.allow_settings = name, serial, server, allow_settings

    def __repr__(self):  # never leaks the server address into logs or tracebacks
        return f'Target({self.name}, {self.serial}, server={"remote" if self.server else "default"})'

    def describe(self):
        return f'{self.name}: serial {self.serial}, adb server {"explicit" if self.server else "default"}'

    def env(self, base=None):
        """Environment for one adb invocation. Always exactly this target's server (set, or removed for the default),
        serial and target name; whatever `base` carried for those is overwritten."""
        env = dict(os.environ if base is None else base)
        if self.server:
            env['ADB_SERVER_SOCKET'] = self.server
        else:  # the adb default: no override can survive from the caller's environment
            for var in ('ADB_SERVER_SOCKET', 'ANDROID_ADB_SERVER_ADDRESS', 'ANDROID_ADB_SERVER_PORT'):
                env.pop(var, None)
        env['ANDROID_SERIAL'] = self.serial
        env['SEGNO_DEVICE_TARGET'] = self.name
        return env

    def adb_cmd(self, *args):
        """argv for `adb -s <serial> <args>`; run it with env=self.env(). Prefer adb()/popen(), which also check."""
        return ['adb', '-s', self.serial, *map(str, args)]

    def redact(self, text):
        """`text` (str or bytes) with this target's adb server address (tcp:host:port, host:port, host) replaced by <remote>:
        adb error messages quote the address; scrub anything that reaches a log or a transcript."""
        if self.server and text:
            host = self.server.split(':')[1] if self.server.startswith('tcp:') else self.server
            if isinstance(text, bytes):
                for needle in (self.server, self.server[4:], host):
                    text = text.replace(needle.encode(), b'<remote>')
            else:
                for needle in (self.server, self.server[4:], host):
                    text = text.replace(needle, '<remote>')
        return text

    def redact_file(self, path):
        """Scrub the address from a log file written by a popen() child (best effort)."""
        path = pathlib.Path(path)
        try:
            data = path.read_bytes()
            clean = self.redact(data)
            if clean != data:
                path.write_bytes(clean)
        except OSError:
            pass

    def _prepare(self, args, kwargs):
        check_allowed(self, args)
        env = kwargs.pop('env', None)
        if env is not None and env.get('ADB_SERVER_SOCKET') not in (None, self.server):
            raise DeviceError('refusing a caller-supplied ADB_SERVER_SOCKET; the target\'s server is fixed')
        kwargs['stdin'] = subprocess.DEVNULL if kwargs.get('stdin') is None else kwargs['stdin']
        return self.env(env)

    def adb(self, *args, **kwargs):
        """subprocess.run of `adb -s <serial> <args>` against this target's server, after check_allowed().
        stdout/stderr are always captured (stdout=None means captured; a file object is allowed for binary output but
        never one of this process's own std streams) and redacted; stderr= is not accepted. kwargs: timeout (default
        120 s), check, text, input, stdout. Returns CompletedProcess with redacted output."""
        if 'stderr' in kwargs:
            raise DeviceError('Target.adb always captures stderr (redacted); do not pass stderr=')
        kwargs.pop('capture_output', None)
        text = kwargs.pop('text', None) or kwargs.pop('universal_newlines', None)
        check = kwargs.pop('check', False)
        kwargs.setdefault('timeout', 120)
        env = self._prepare(args, kwargs)
        stdout = kwargs.pop('stdout', None)
        stdout = subprocess.PIPE if stdout is None else _own_stream(stdout)
        try:
            r = subprocess.run(self.adb_cmd(*args), env=env, stdout=stdout, stderr=subprocess.PIPE, **kwargs)
        except subprocess.TimeoutExpired as e:
            raise subprocess.TimeoutExpired(e.cmd, e.timeout, self.redact(e.output), self.redact(e.stderr)) from None
        out, err = self.redact(r.stdout), self.redact(r.stderr)
        if text:
            out = out.decode('utf-8', 'replace') if isinstance(out, bytes) else out
            err = err.decode('utf-8', 'replace') if isinstance(err, bytes) else err
        if check and r.returncode:
            raise subprocess.CalledProcessError(r.returncode, r.args, out, err)
        return subprocess.CompletedProcess(r.args, r.returncode, out, err)

    def popen(self, *args, **kwargs):
        """subprocess.Popen of `adb -s <serial> <args>` (same checks and env as adb()). stdout and stderr go to DEVNULL unless
        the caller passes a file (never one of this process's std streams, never None/inherit); if the caller sends output
        to a log file, run redact_file() on it afterwards (in a finally)."""
        env = self._prepare(args, kwargs)
        stdout, stderr = kwargs.pop('stdout', None), kwargs.pop('stderr', None)
        stdout = subprocess.DEVNULL if stdout is None else _own_stream(stdout)
        stderr = subprocess.DEVNULL if stderr is None else (stderr if stderr == subprocess.STDOUT else _own_stream(stderr))
        return subprocess.Popen(self.adb_cmd(*args), env=env, stdout=stdout, stderr=stderr, **kwargs)


def _own_stream(stream):
    """Reject this process's own stdin/stdout/stderr as an output target (inherited streams would bypass redaction)."""
    if stream in (subprocess.DEVNULL, subprocess.PIPE):
        return stream
    try:
        fd = stream if isinstance(stream, int) else stream.fileno()
    except (AttributeError, OSError, ValueError):
        return stream
    if fd in (0, 1, 2):
        raise DeviceError('refusing to send adb output to this process\'s own stdout/stderr (it would bypass redaction)')
    return stream


def resolve(name=None, allow_any=False, allow_settings=False):
    """Target for a role name (default SEGNO_DEVICE_TARGET, else primary). With allow_any, 'any-test' picks the first configured
    test role, else primary (only for describe: a lock, not this call, decides which free device a run uses).
    allow_settings=True lets this Target run the settings-changing adb commands the policy knows (settings put, wm size, ...);
    never on primary. Fails closed with DeviceError: unknown/empty name, unconfigured role, INVALID configuration of any
    role, a default server that is another role's server, or two roles that are the same (server, serial)."""
    if name is None:
        name = os.environ.get('SEGNO_DEVICE_TARGET') or PRIMARY
    if name == ANY_TEST and allow_any:   # describe only: a first guess; the lock decides which free, reachable device a run uses
        name = (configured_test_roles() or [PRIMARY])[0]
    if name not in ROLES:
        raise DeviceError(f'unknown device target {name!r}; known: {", ".join(ROLES)}, {ANY_TEST}')
    if allow_settings and name == PRIMARY:
        raise DeviceError('refusing system-settings changes on primary (the owner\'s Android Auto device); use a test device (secondary/tertiary/quaternary)')
    inherited = os.environ.get('ADB_SERVER_SOCKET') or None   # the original default server, read once here
    specs = {role: role_spec(role) for role in ROLES}         # raises on any invalid role configuration
    spec = specs[name]
    if spec is None:
        raise DeviceError(f'{name} is not configured (set ${role_env(name)} or {role_key(name)} in {properties_path()})')
    identities = {}
    for role, other in specs.items():   # two roles must never be the same (server, serial): separate locks, one device
        if other is None:
            continue
        identity = (other.server or inherited, other.serial)
        if identity in identities:
            raise DeviceError(f'{identities[identity]} and {role} resolve to the same device (adb server and serial); fix the configuration')
        identities[identity] = role
    if spec.server is None and inherited:
        for other, o in specs.items():   # an env left pointing at another role's adb server must not pass as this role's default
            if other != name and o is not None and o.server == inherited:
                raise DeviceError(f'{name} would use the default adb server, which is {other}\'s adb server (ADB_SERVER_SOCKET); refusing')
    return Target(name, spec.serial, spec.server or inherited, allow_settings)


# ---- adb command policy: an ALLOWLIST ---------------------------------------------------------------------------------
# Only the command shapes below pass, on every role. Everything else is refused. Settings-changing shapes additionally need
# Target.allow_settings (a test role resolved with allow_settings=True). Shell commands must be one plain command.
_SHELL_FORBIDDEN = frozenset(';&|<>$`\\\'"(){}\n\r')
_SHELL_OPTIONS = frozenset({'-n', '-T', '-t', '-tt', '-x', '-e'})  # adb shell's own flags, dropped before parsing
_ISOLATED_PKG = re.compile(r'io\.github\.segno_app\.android(\.[a-z][a-z0-9_]*)+|io\.github\.segno_app\.benchmark')
_WORD = re.compile(r'[A-Za-z0-9._:=,/+@%#\-]+')
_PERMISSION = re.compile(r'android\.permission\.[A-Z_]+')


def is_test_package(pkg):
    """io.github.segno_app.android.<suffix>[.test] or io.github.segno_app.benchmark[.test]: an isolated test package, never a protected one."""
    base = pkg.removesuffix('.test')
    return bool(_ISOLATED_PKG.fullmatch(base)) and base not in PROTECTED and pkg not in PROTECTED


# On the primary emulator only, the owner's io.github.segno_app.android may be installed over, started or stopped (never uninstalled
# or cleared: OWNER_APP). Everywhere else PROTECTED stays absolute.
PRIMARY_TOUCHABLE = frozenset({'io.github.segno_app.android'})


def owner_app_touchable(target):
    """True only for the primary role on its own emulator serial on the plain local adb server (no ADB_SERVER_SOCKET, no
    explicit server in the configuration, no ANDROID_ADB_SERVER_ADDRESS/PORT): only there may the owner's app be changed.
    Another server's emulator-5556 never qualifies."""
    return (target is not None and target.name == PRIMARY and target.serial == PRIMARY_SERIAL and target.server is None
            and not os.environ.get('ANDROID_ADB_SERVER_ADDRESS') and not os.environ.get('ANDROID_ADB_SERVER_PORT'))


# The owner's app: may be installed (demo installs, a verified APK),
# but never uninstalled or cleared (keep in sync with apk_guard.OWNER_APP).
OWNER_APP = frozenset({'io.github.segno_app.android'})


def is_removable(pkg, owner_ok=False):
    """is_touchable, except the owner's app: never uninstalled or cleared."""
    return is_touchable(pkg, owner_ok) and pkg.removesuffix('.test') not in OWNER_APP


def is_touchable(pkg, owner_ok=False):
    """An isolated test package, or (owner_ok, primary only) the owner's io.github.segno_app.android / its .test package."""
    return is_test_package(pkg) or (owner_ok and pkg.removesuffix('.test') in PRIMARY_TOUCHABLE)


def _protected_in(word, owner_ok=False):
    protected = PROTECTED - PRIMARY_TOUCHABLE if owner_ok else PROTECTED
    return any(part in protected or part.removesuffix('.test') in protected for part in re.split(r'[/=:]', word))


def shell_tokens(args):
    """Tokens of an `adb shell`/`exec-out` command (the arguments after the verb). DeviceError for forms that cannot be
    checked: sh -c, quotes, ; & | < > $ ` \\ ( ) { }, empty commands."""
    args = [str(a) for a in args]
    while args and args[0] in _SHELL_OPTIONS:
        args = args[1:]
    cmd = ' '.join(args)
    bad = sorted(set(cmd) & _SHELL_FORBIDDEN)
    if bad:
        raise DeviceError(f'unsupported shell form (characters {" ".join(bad)}): run one plain command per adb call')
    tokens = cmd.split()
    if not tokens:
        raise DeviceError('adb shell without a command (interactive shell) is not supported')
    if any(t.startswith('#') for t in tokens):
        raise DeviceError('unsupported shell form (comment)')
    return tokens


def _deny(tokens, why=''):
    raise DeviceError(f'refusing adb shell command {tokens[0]!r}{(": " + why) if why else ""} (not in the allowlist; '
                      'see docs/rules/devices.md "Device roles")')


def _safe_path(path, prefixes):
    return any(path.startswith(p) for p in prefixes) and '..' not in path.split('/') and _WORD.fullmatch(path.replace('*', '')) is not None


def _skip_user(rest):
    """Drop a leading `--user <id>` (or `--user=<id>`)."""
    if rest[:1] == ['--user'] and len(rest) >= 2:
        return rest[2:]
    return rest


_DUMPSYS_READ = frozenset({'activity', 'window', 'package', 'media_session', 'audio', 'notification', 'meminfo', 'gfxinfo', 'input_method',
                           'display', 'power', 'SurfaceFlinger', 'mediarouter', 'media.audio_flinger', 'cpuinfo', 'usagestats',
                           'connectivity', 'wifi', 'media.metrics', 'media.player'})
_PACKAGE = re.compile(r'[a-z][a-z0-9_]*(\.[a-z0-9_]+)+')
_DUMPSYS_BARE = frozenset({'battery', 'deviceidle', 'alarm', 'jobscheduler'})   # read-only only without arguments
_INPUT_SUBS = frozenset({'keyevent', 'tap', 'swipe', 'text', 'press', 'roll', 'draganddrop', 'motionevent', 'keycombination'})
_INPUT_SOURCES = frozenset({'touchscreen', 'keyboard', 'mouse', 'dpad', 'trackball', 'touchpad', 'gamepad', 'stylus', 'joystick'})
_INSTRUMENT_FLAGS = frozenset({'-w', '-r', '--no-hidden-api-checks', '--no-isolated-storage'})
# `am instrument --no-window-animation` sets the device's animation scales to 0 for the run: a settings change (test roles only).
_INSTRUMENT_SETTINGS_FLAGS = frozenset({'--no-window-animation'})
_RELATIVE_FILE_CMDS = frozenset({'ls', 'cat', 'touch', 'rm', 'mkdir', 'stat'})


def _allow_shell(t, settings_ok, exec_out=False, owner_ok=False):
    """Raise DeviceError unless the tokenised shell command `t` is an allowlisted shape."""
    cmd, rest = t[0], t[1:]
    if exec_out and cmd not in ('screencap', 'run-as', 'cat'):
        _deny(t, 'exec-out only carries screencap / run-as cat')
    if cmd == 'getprop' and len(rest) <= 1 and all(_WORD.fullmatch(x) for x in rest):
        return
    if cmd in ('uptime', 'date', 'id') and not rest:
        return
    if cmd == 'ps' and all(x.startswith('-') for x in rest):
        return
    if cmd == 'pidof' and rest and all(_WORD.fullmatch(x) for x in rest):
        return
    if cmd == 'pm' and rest:
        sub, a = rest[0], _skip_user(rest[1:])
        if sub == 'list' and a[:1] == ['packages'] and all(_WORD.fullmatch(x) for x in a[1:]):
            return
        if sub == 'path' and len(a) == 1 and _WORD.fullmatch(a[0]):
            return
        if sub == 'uninstall':
            a = [x for x in a if x != '-k']
            if len(a) == 1 and is_removable(a[0], owner_ok):
                return
        if sub == 'clear' and len(a) == 1 and is_removable(a[0], owner_ok):
            return
        if sub in ('grant', 'revoke') and len(a) == 2 and is_touchable(a[0], owner_ok) and _PERMISSION.fullmatch(a[1]):
            return
        _deny(t, 'pm: only list packages, path, and uninstall/clear/grant/revoke on an isolated test package')
    if cmd == 'dumpsys' and rest:
        if rest[0] in _DUMPSYS_READ and all(_WORD.fullmatch(x) for x in rest[1:]):
            return
        if rest[0] in _DUMPSYS_BARE and len(rest) == 1:
            return
        # BAT-1a: batterystats reads (optionally --charged, optionally one package); never its writing options.
        if rest[0] == 'batterystats' and all(x == '--charged' or _PACKAGE.fullmatch(x) for x in rest[1:]) and len(rest) <= 3:
            return
        # BAT-1a: a simulated unplug (batterystats only counts on battery) and its reset: device state, test roles only.
        if settings_ok and rest in (['battery', 'unplug'], ['battery', 'reset'], ['batterystats', '--reset']):
            return
        _deny(t, 'dumpsys: only read-only services' + ('' if settings_ok else ' (battery unplug/reset needs system_settings)'))
    if cmd == 'settings':
        a = _skip_user(rest)
        if a[:1] in (['get'], ['list']) and len(a) >= 2 and all(_WORD.fullmatch(x) for x in a[1:]):
            return
        if a[:1] in (['put'], ['delete'], ['reset']) and settings_ok and all(_WORD.fullmatch(x) for x in a[1:]):
            return
        _deny(t, 'settings: get/list only' + ('' if settings_ok else ' (put/delete/reset need a test role resolved with system_settings)'))
    if cmd == 'wm':
        if rest in (['size'], ['density']):
            return
        if rest[:1] in (['size'], ['density']) and len(rest) == 2 and settings_ok and _WORD.fullmatch(rest[1]):
            return
        _deny(t, 'wm: bare size/density only' + ('' if settings_ok else ' (changing them needs a test role resolved with system_settings)'))
    if cmd == 'cmd' and rest:
        if rest[0] == 'statusbar' and rest[1:2] in (['collapse'], ['expand-notifications'], ['expand-settings']) and len(rest) == 2:
            return
        if rest[0] == 'package' and rest[1:2] in (['list'], ['path'], ['resolve-activity'], ['query-activities']) \
                and all(_WORD.fullmatch(x) for x in rest[2:]):
            return
        if rest[0] == 'uimode' and settings_ok and all(_WORD.fullmatch(x) for x in rest[1:]):
            return
        if rest[0] == 'connectivity' and rest[1:2] == ['airplane-mode'] and rest[2:] in (['enable'], ['disable']) and settings_ok:
            return   # airplane mode is a device-wide setting: test roles resolved with allow_settings only
        _deny(t, 'cmd: statusbar collapse/expand and package queries only' + ('' if settings_ok else ' (uimode needs system_settings)'))
    if cmd == 'svc' and len(rest) == 2 and rest[0] in ('wifi', 'data') and rest[1] in ('enable', 'disable') and settings_ok:
        return   # radios: a device-wide setting, test roles resolved with allow_settings only
    if cmd == 'input' and rest:
        a = rest[1:] if rest[0] in _INPUT_SOURCES else rest
        if a and a[0] in _INPUT_SUBS and all(_WORD.fullmatch(x) for x in a[1:]):
            return
        _deny(t, 'input: keyevent/tap/swipe/text/press only')
    if cmd == 'am' and rest:
        sub, a = rest[0], _skip_user(rest[1:])
        words = [x for x in rest if _WORD.fullmatch(x)]
        if len(words) != len(rest):
            _deny(t, 'am: unsupported argument characters')
        if any(_protected_in(x, owner_ok) for x in rest):
            _deny(t, 'am: protected package')
        if sub in ('start', 'start-activity') and any(is_touchable(x.split('/')[0], owner_ok) for x in a):
            return
        if sub == 'force-stop' and len(a) == 1 and is_touchable(a[0], owner_ok):
            return
        if sub == 'instrument':
            comp, opts = a[-1:], a[:-1]
            if comp and '/' in comp[0] and is_touchable(comp[0].split('/')[0], owner_ok) \
                    and _instrumentation_target_ok(comp[0].split('/')[0], owner_ok):
                i = 0
                while i < len(opts):
                    if opts[i] in _INSTRUMENT_FLAGS or (settings_ok and opts[i] in _INSTRUMENT_SETTINGS_FLAGS):
                        i += 1
                    elif opts[i] == '-e' and i + 2 < len(opts):
                        i += 3
                    else:
                        break
                else:
                    return
        _deny(t, 'am: start/force-stop/instrument on an isolated test package only')
    if cmd == 'nc':   # TCP connect probe from the device (QA reachability): nc -z -w <1..30> <host> <port>
        if len(rest) == 5 and rest[0] == '-z' and rest[1] == '-w' and rest[2].isdigit() and 1 <= int(rest[2]) <= 30 \
                and re.fullmatch(HOST_RE, rest[3]) and rest[4].isdigit() and 0 < int(rest[4]) < 65536:
            return
        _deny(t, 'nc: only `nc -z -w <seconds> <host> <port>`')
    if cmd == 'screencap' and all(x == '-p' or _safe_path(x, ('/sdcard/',)) for x in rest):
        return
    if cmd == 'screenrecord' and rest and _safe_path(rest[-1], ('/sdcard/',)) and \
            all(_WORD.fullmatch(x) for x in rest[:-1]) and '--output-format' not in rest:
        return
    if cmd == 'logcat' and '-f' not in rest and all(re.fullmatch(r'[-A-Za-z0-9_.:*/]+', x) for x in rest):
        return
    if cmd == 'rm' and rest and all(x in ('-f', '-r', '-rf', '-fr') or _safe_path(x, ('/sdcard/qa-tmp-',)) for x in rest) \
            and any(not x.startswith('-') for x in rest):
        return
    if cmd in ('touch', 'mkdir') and rest and all(x == '-p' or _safe_path(x, ('/sdcard/qa-tmp-',)) for x in rest):
        return
    if cmd in ('ls', 'cat', 'stat') and rest and all(x.startswith('-') or _safe_path(x, ('/sdcard/', '/data/local/tmp/')) for x in rest):
        return
    if cmd == 'run-as' and len(rest) >= 3 and is_touchable(rest[0], owner_ok) and rest[1] in _RELATIVE_FILE_CMDS \
            and all(x.startswith('-') or (not x.startswith('/') and '..' not in x.split('/') and _WORD.fullmatch(x)) for x in rest[2:]):
        return
    _deny(t)


_VERIFIED_APKS = {}   # resolved path -> (package, size, mtime_ns, instrumented target or None), filled by apk_guard


def register_verified_apk(path, package, instruments=None):
    """Called by apk_guard once it has checked the APK's manifest package; only registered, unchanged files can be installed."""
    p = pathlib.Path(path).resolve()
    st = p.stat()
    _VERIFIED_APKS[str(p)] = (package, st.st_size, st.st_mtime_ns, instruments)


def _verified_apk(path, owner_ok=False):
    p = pathlib.Path(path).resolve()
    entry = _VERIFIED_APKS.get(str(p))
    try:
        st = p.stat()
    except OSError:
        entry = None
    if entry is None or (st.st_size, st.st_mtime_ns) != entry[1:3]:
        raise DeviceError('refusing to install an APK that apk_guard did not verify (or that changed since): '
                          'call apk_guard.verify*() and install the path it returns')
    if not (is_touchable(entry[0], owner_ok) or entry[0] in ('io.github.segno_app.benchmark',)):
        raise DeviceError(f'refusing to install package {entry[0]}')
    if entry[3] is not None and not is_touchable(entry[3], owner_ok):   # an instrumentation APK may only target what this device allows
        raise DeviceError(f'refusing to install {entry[0]}: it instruments {entry[3]}, which this device protects')


def _instrumentation_target_ok(runner, owner_ok):
    """`<pkg>.test` instruments `<pkg>` (covered by is_touchable). The benchmark runner's target is only known from its
    manifest: it may run only if apk_guard verified it in this process with a target this device allows."""
    if runner.removesuffix('.test') != 'io.github.segno_app.benchmark':
        return True
    targets = [e[3] for e in _VERIFIED_APKS.values() if e[0] == runner and e[3] is not None]
    return bool(targets) and all(is_touchable(t, owner_ok) for t in targets)


def check_allowed(target, args):
    """Raise DeviceError unless this adb command is an allowlisted shape for the target (see _allow_shell and below)."""
    args = [str(a) for a in args]
    if not args:
        raise DeviceError('empty adb command')
    if args[0].startswith('-'):
        raise DeviceError(f'refusing adb option {args[0]!r}: the target fixes the server and serial')
    verb, rest = args[0], args[1:]
    if verb in ('get-state', 'get-serialno', 'devices', 'wait-for-device') and not rest:
        return
    if verb == 'logcat' and '-f' not in rest and all(re.fullmatch(r'[-A-Za-z0-9_.:*/]+', x) for x in rest):
        return
    if verb in ('shell', 'exec-out'):
        _allow_shell(shell_tokens(rest), target.allow_settings, exec_out=(verb == 'exec-out'), owner_ok=owner_app_touchable(target))
        return
    if verb in ('install', 'install-multiple'):
        paths = [x for x in rest if x not in ('-r', '-t', '-d', '-g')]
        if not paths or any(x.startswith('-') for x in paths):
            raise DeviceError('install: only -r -t -d -g and verified APK paths are supported')
        for path in paths:
            _verified_apk(path, owner_app_touchable(target))
        return
    if verb == 'uninstall':
        pkgs = [x for x in rest if x != '-k']
        if len(pkgs) == 1 and is_removable(pkgs[0], owner_app_touchable(target)):
            return
        raise DeviceError('refusing adb uninstall: only isolated test packages (io.github.segno_app.android.<suffix>[.test])')
    if verb == 'pull' and len(rest) == 2 and _safe_path(rest[0], ('/sdcard/', '/data/local/tmp/')):
        return
    if verb == 'push' and len(rest) == 2 and _safe_path(rest[1], ('/sdcard/qa-tmp-',)):
        return
    raise DeviceError(f'unsupported adb command {verb!r} (not in the allowlist; adb server commands are never allowed)')


def installed_packages(target, prefix='io.github.segno_app.android', timeout=60):
    """Packages on the target device whose name starts with `prefix` (read-only `pm list packages`)."""
    r = target.adb('shell', 'pm', 'list', 'packages', prefix, text=True, timeout=timeout)
    if r.returncode != 0:
        raise DeviceError(f'pm list packages failed on {target.name} (rc={r.returncode})')
    return sorted(l.split(':', 1)[1].strip() for l in r.stdout.splitlines()
                  if l.startswith('package:') and l.split(':', 1)[1].strip().startswith(prefix))


def lock_path(role):
    """with-lock.sh's lock directory for a role (primary keeps the pre-roles name segno-device.lock)."""
    name = 'device' if role == PRIMARY else f'device-{role}'
    return pathlib.Path(os.environ.get('SEGNO_LOCK_DIR') or '/tmp') / f'segno-{name}.lock'


def lock_holder(role):
    """'free', 'stale ...' or 'held by pid N (<elapsed>, <program>)' for the role's lock, using with-lock.sh's rules (holder
    gone = stale; no pid file after 2 minutes = stale). Only the program name is shown, never its arguments (they can carry
    addresses or credentials)."""
    path = lock_path(role)
    if not path.is_dir():
        return 'free'
    try:
        pid = int((path / 'pid').read_text().strip())
    except (OSError, ValueError):
        try:
            old = time.time() - path.stat().st_mtime > 120
        except OSError:
            return 'free'
        return 'stale (no pid; taken over on next use)' if old else 'held (no pid yet)'
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return f'stale (pid {pid} gone; taken over on next use)'
    except PermissionError:
        pass
    r = subprocess.run(['ps', '-o', 'etime=,comm=', '-p', str(pid)], capture_output=True, text=True)
    parts = r.stdout.split(None, 1)
    info = f'{parts[0]}, {os.path.basename(parts[1].strip())}' if len(parts) == 2 else ''
    return f'held by pid {pid}' + (f' ({info})' if info else '')


def status():
    """One line per role: configuration (no addresses), reachability (adb get-state, 10 s) and lock holder."""
    rc = 0
    for role in ROLES:
        try:
            target = resolve(role)
        except DeviceError as e:
            print(f'{role}: {"not configured" if "not configured" in str(e) else f"invalid configuration ({e})"}')
            if 'not configured' not in str(e):
                rc = 1
            continue
        try:
            r = target.adb('get-state', timeout=10, text=True)
            state = r.stdout.strip() if r.returncode == 0 else 'unreachable'
        except subprocess.TimeoutExpired:
            state = 'unreachable (timeout)'
        except FileNotFoundError:
            state = 'unknown (adb not on PATH; source scripts/lib/env.sh)'
        print(f'{target.describe()}; state {state or "unknown"}; lock {lock_holder(role)}')
    return rc


def main(argv):
    """CLI: `devices.py describe [target]` | `devices.py status` | `devices.py exec <target> -- <adb args...>`.
    Prints no addresses."""
    if not argv or argv[0] not in ('describe', 'status', 'exec', 'reachable', 'qa-probe'):
        sys.exit('usage: devices.py describe [role] | status | reachable <role> [seconds] | qa-probe <role> | exec <role> -- <adb args...>')
    try:
        if argv[0] == 'describe':
            print(resolve(argv[1] if len(argv) > 1 else None, allow_any=True).describe())
            return 0
        if argv[0] == 'status':
            return status()
        if argv[0] == 'reachable':   # exit 0 up, 1 down, 3 the probe could not run (used by with-lock.sh any-test)
            try:
                state = probe_state(resolve(argv[1]), timeout=int(argv[2]) if len(argv) > 2 else 5)
            except (DeviceError, ValueError, IndexError):
                return 3
            return {'up': 0, 'down': 1}.get(state, 3)
        if argv[0] == 'qa-probe':   # run under the role's lock: 0 QA reachable from the device, 1 not, 2 no QA configured, 3 unknown, 4 device down
            target = resolve(argv[1])
            state = probe_state(target)
            if state != 'up':
                return 4 if state == 'down' else 3
            result = qa_reachable(target)
            return 3 if result is None and qa_endpoint() is not None else 2 if result is None else 0 if result else 1
        target = resolve(argv[1])
        rest = argv[2:]
        rest = rest[1:] if rest[:1] == ['--'] else rest
        r = target.adb(*rest, timeout=300, text=True)
        sys.stdout.write(r.stdout); sys.stderr.write(r.stderr)
        return r.returncode
    except DeviceError as e:
        sys.exit(f'devices: {e}')


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
