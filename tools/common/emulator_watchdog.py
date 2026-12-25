#!/usr/bin/env python3
"""Dev-host emulator watchdog (EM-1): restart a missing dev-host test emulator within minutes, without anyone at the Mac.

Usage: scripts/emulator-watchdog.sh --once [--dry-run] [--role R ...] | --loop [SECONDS] [--dry-run] | --kick ROLE

Watched roles: tertiary and quaternary (the emulators on <dev-host>), each only while it is configured with an explicit
(remote) adb server; a role configured on the local adb server is never touched. Per role and pass:
  up        `adb devices` lists the serial as `device` and `getprop sys.boot_completed` is 1: nothing to do.
  booting   listed in any state but `device` (offline, authorizing, connecting, unauthorized, ...) or `device` without
            boot_completed: wait, never restart (a booting emulator must not get a second instance). Booting for more than 15 min logs "needs the owner" once.
  unknown   adb could not run, or the adb server is slow/unreachable/failed (timeout, rc != 0): nothing is known, so never a
            restart; logged once, and "adb not answering for N min: needs the owner / check host" after 30 min.
  down      NOT LISTED by an adb server that answered (rc 0 with its device list): restart it with its own start script on <dev-host>
            over SSH (`<start script> <AVD>`, see START_KEY and AVD_KEYS; nothing else ever runs there),
            then wait (<= 4 min, `--kick`/`--once`/`--loop` alike) for `device` and sys.boot_completed=1 and log the outcome.
Limits: at most one restart per role per 10 min; never a role whose with-lock device lock is held by a live process; after
3 failed restarts within an hour the role is given up (one "needs the owner" line) until the marker file
reports/emulator-watchdog.<role>.needs-owner is removed by hand, or the role is seen up again. If the state file cannot be
written or read, nothing is restarted (fail safe). `--no-wait` (run_suite preflight): kick the restart, do not wait for boot;
a start that is never seen up counts as a failed restart at the next decision. One watchdog acts at a time (flock on
$SEGNO_LOCK_DIR/segno-emulator-watchdog.lock); `--once`/`--loop` wait for it (bounded), `--kick` skips when it is held.

The only other thing run on <dev-host>: a read-only `journalctl --user` (20 s cap) before a restart, to log one oom-kill line
(time + 'emulator scope'/'other').
The SSH destination is an alias from configuration, never from tracked files: $SEGNO_DEVHOST_SSH, else the key
`segno.devhost.ssh` in ~/.segno-dev.properties (an ~/.ssh/config Host alias; BatchMode, never a password). It is never printed.
Without it a needed restart is reported as "cannot restart: no SSH alias configured" (`--kick` stays silent).

Log: $SEGNO_WORK_ROOT/reports/emulator-watchdog.log, one line per event (repeated identical states are not repeated), no
hosts or addresses; rotated to .log.1 at 1 MB. State (restart times, failures): emulator-watchdog.state.json next to it.
Exit: --once 0 = every watched configured role is up, 1 = one is still down/booting, 2 = usage/configuration error.
--dry-run probes (read-only adb, plus the read-only GPU footprint SSH below) and prints what it would do; no stop/start SSH,
no lock, no state or log writes.

Memory-footprint restarts (EM-1b/EM-1c): the emulators' host-GPU path leaks i915 buffers (shmem, unevictable) until <dev-host> runs out of
memory. Once per pass (--once/--loop, not --kick/--no-wait) ONE read-only, bounded SSH call (`timeout 20 sh -s`, script on stdin,
FOOTPRINT_SCRIPT) reads per qemu-system-x86 process its AVD (`-avd` in /proc/<pid>/cmdline) and the sum of
`drm-resident-system0` over /proc/<pid>/fdinfo/* (deduplicated by drm-client-id), in KiB; only AVD names and numbers come back.
An emulator without i915 buffers (`-gpu swiftshader_indirect`) reads 0 GPU and is judged on its process memory. The value is logged at most every
30 min per role and on every change of event. A read failure, or no process for the role's AVD, is "unknown": never a restart.
EM-1c: the same call also reads each process's RssAnon (/proc/<pid>/status; anonymous memory only, so i915 buffers the process
CPU-maps are not counted again in the GPU sum; on the real host RssShmem is ~1 MB, i.e. the overlap is negligible); footprint = RssAnon + GPU, logged as
"memory 9.4 GB (process 4.7 + GPU 4.7)"; an unreadable RSS is unknown. A role that is up with a footprint above MEM_LIMIT_GB
(9 GB; $SEGNO_WATCHDOG_MEM_LIMIT_MB overrides, for tests) is restarted only
when idle: its with-lock device lock is taken non-blockingly (mkdir + pid + token, as scripts/with-lock.sh; never stolen, even
from a dead holder: with-lock recovers those) so no agent claims it mid-restart, and released after boot or on failure. Busy ->
"over 9.0 GB, waiting for idle", retried next pass. Restart = stop with one bounded SSH call on <dev-host>
(`~/android-sdk/platform-tools/adb -s <serial> emu kill`, the console listens there only; serial must be emulator-<n>), wait
<= 60 s until the serial is gone from `adb devices`, then the start script and boot wait as above. Same rate limit as a down
restart (shared start times); a stop that does not take effect or a boot that does not come up is a memory-restart failure, and so is a footprint still over the limit on the first read within 30 min after a
successful restart (RESTART_RECHECK); 3 in an
hour pause memory restarts ("needs the owner") until they age out (not sticky: no marker file, so 3 attempts per hour continue
while a stop keeps failing). A failed stop keeps its start time, so the 10 min rate limit applies. A role lock whose holder
process is dead is recovered with with-lock's own protocol (logged "stale lock recovered"). SIGTERM/SIGHUP exit through the
normal cleanup, so a held role lock is released. Unknown, never a restart: unreadable fdinfo, a hardware-GPU emulator with no
DRM client fd, or an AVD process whose cmdline lacks the role's console port (`-port <n>`, n from serial emulator-<n>). 0 GB is
read only from `-gpu swiftshader*` processes (no i915 buffers). One pass can hold the lock for a down restart plus a GPU
restart, longer than HOLD_WAIT; a waiting --once then reports "held the lock too long" (harmless). The allow rule `scripts/emulator-watchdog.sh:*` covers the SSH.
"""
import argparse, fcntl, json, os, pathlib, random, re, shutil, signal, subprocess, sys, time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import devices, javaprops, paths  # noqa: E402

# The dev host's start script and AVD names: keys in ~/.segno-dev.properties, else these defaults (docs/emulators.md).
START_KEY, START_DEFAULT = 'segno.devhost.startScript', '~/start-devhost-emulator.sh'
AVD_KEYS = {devices.TERTIARY: 'segno.devhost.avd.tertiary', devices.QUATERNARY: 'segno.devhost.avd.quaternary'}
AVD_DEFAULTS = {devices.TERTIARY: 'Segno_Devhost_Tertiary', devices.QUATERNARY: 'Segno_Devhost_Quaternary'}
DEVHOST_ROLES = tuple(AVD_KEYS)
_SCRIPT = re.compile(r'~/[A-Za-z0-9._-]+\.sh')
_AVD = re.compile(r'[A-Za-z0-9_]+')


def _devhost_setting(key, default, pattern):
    try:
        value = javaprops.parse_file(str(devices.properties_path())).get(key, '').strip()
    except OSError:
        value = ''
    if not value:
        return default
    if not pattern.fullmatch(value):
        raise ValueError(f'{key} in {devices.properties_path()} has characters a dev-host setting never has')
    return value


def avd_name(role):
    """The AVD of a dev-host role on <dev-host>."""
    return _devhost_setting(AVD_KEYS[role], AVD_DEFAULTS[role], _AVD)


def start_command(role):
    """What the watchdog runs on <dev-host> to start a role's emulator."""
    return f'{_devhost_setting(START_KEY, START_DEFAULT, _SCRIPT)} {avd_name(role)}'
SSH_ENV, SSH_KEY = 'SEGNO_DEVHOST_SSH', 'segno.devhost.ssh'
_ALIAS = re.compile(r'[A-Za-z0-9][A-Za-z0-9._-]*(@[A-Za-z0-9][A-Za-z0-9._-]*)?')   # never an ssh option (-o...)
UNKNOWN_STUCK = 1800   # adb silent for this long: say so (once)
MIN_GAP = 600          # at most one restart per role per 10 min
FAIL_WINDOW = 3600     # give up after MAX_FAILS failed restarts within this window
MAX_FAILS = 3
BOOT_WAIT = 240        # wait for device + boot_completed after a restart
BOOT_STUCK = 900       # booting longer than this: say so (once)
SSH_TIMEOUT = 120
SSH_TIMEOUT_NOWAIT = 30
OOM_TIMEOUT = 20
LOCK_YOUNG = 120      # a lock dir without a pid file younger than this is a holder still starting
LOG_MAX = 1_000_000
MEM_LIMIT_GB = 9   # EM-1c: footprint = qemu RssAnon + GPU resident buffers
MEM_LIMIT_ENV = 'SEGNO_WATCHDOG_MEM_LIMIT_MB'
RESTART_RECHECK = 1800   # a footprint still over the limit this soon after a successful restart counts as a failed restart
GPU_LOG_EVERY = 1800   # log the footprint at most every 30 min per role (plus on every event change)
FOOTPRINT_TIMEOUT = 30
STOP_TIMEOUT = 30
STOP_WAIT = 60
HOLD_WAIT = FOOTPRINT_TIMEOUT + STOP_TIMEOUT + STOP_WAIT + SSH_TIMEOUT + BOOT_WAIT + 60   # longest pass a peer waits for
_SERIAL = re.compile(r'emulator-[0-9]+')
# Read-only. Runs under `timeout 20 sh -s` on <dev-host>; prints `FP <avd> <console port|-> <GPU KiB|?> <RssAnon KiB|?>` per qemu process, then END.
# `?` = unknown: no fdinfo file could be read (permission, race), or no DRM client fd was found on a hardware-GPU emulator.
# 0 only for a process started with `-gpu swiftshader*` (software rendering: no i915 buffers) that has no DRM client fds.
FOOTPRINT_SCRIPT = r'''for p in $(pgrep -x qemu-system-x86); do
  c=$(tr '\0' '\n' < /proc/$p/cmdline 2>/dev/null)
  a=$(printf '%s\n' "$c" | sed -n '/^-avd$/{n;p;q;}')
  o=$(printf '%s\n' "$c" | sed -n '/^-port$/{n;p;q;}')
  g=$(printf '%s\n' "$c" | sed -n '/^-gpu$/{n;p;q;}')
  case "$g" in swiftshader*) w=1 ;; *) w=0 ;; esac
  r=$(awk '/^RssAnon:/ { print $2; exit }' /proc/$p/status 2>/dev/null)
  k=$(grep -sH -e '^pos:' -e '^drm-client-id:' -e '^drm-resident-system0:' /proc/$p/fdinfo/* | awk -F: -v sw=$w '
    $2 == "pos" { np++ }
    $2 == "drm-client-id" { split($3, w, " "); c[$1] = w[1]; nd++ }
    $2 == "drm-resident-system0" { n = split($3, w, " "); v = w[1] + 0; u = (n > 1) ? w[2] : "";
      if (u == "MiB") v *= 1024; else if (u == "GiB") v *= 1048576; else if (u != "KiB") v /= 1024; r[$1] = v; nd++ }
    END { if (np == 0 || (nd == 0 && !sw)) { printf "?"; exit }
      s = 0; for (f in r) { id = (f in c) ? c[f] : f; if (!(id in seen)) { seen[id] = 1; s += r[f] } } printf "%d", s }')
  echo "FP ${a:--} ${o:--} ${k:-?} ${r:-?}"
done
echo END
'''
POLL = 5


def report_dir():
    return paths.work_root() / 'reports'


def lock_file():
    return pathlib.Path(os.environ.get('SEGNO_LOCK_DIR') or '/tmp') / 'segno-emulator-watchdog.lock'


def ssh_alias():
    """The configured SSH alias for <dev-host>, or None. Raises ValueError (no value in the message) when it looks unsafe."""
    value = os.environ.get(SSH_ENV, '').strip()
    if not value:
        try:
            value = javaprops.parse_file(str(devices.properties_path())).get(SSH_KEY, '').strip()
        except OSError:
            value = ''
    if not value:
        return None
    if not _ALIAS.fullmatch(value):
        raise ValueError(f'{SSH_KEY} / ${SSH_ENV} is not a plain ssh alias ([user@]name)')
    return value


# ---- decision logic (pure, unit-tested) --------------------------------------------------------------------------------

def classify(listed, boot_completed):
    """listed: the serial's state in `adb devices` ('device', 'offline', ..., None = not listed / server silent).
    None = the server ANSWERED and the serial is not in its list. 'error' = adb could not run here, 'unreachable' = the server
    timed out / failed. -> 'up' | 'booting' | 'unknown' | 'down'. Only None is down."""
    if listed in ('error', 'unreachable'):
        return 'unknown'
    if listed is None:
        return 'down'
    if listed == 'device':
        return 'up' if boot_completed == '1' else 'booting'
    return 'booting'   # offline / authorizing / connecting / unauthorized / ...: the process exists, so wait, never restart


def decide(state, role_state, now):
    """Action for a role: 'ok', 'wait' (booting or a restart in flight), 'rate-limited', 'gave-up' or 'restart'."""
    if state == 'up':
        return 'ok'
    if state in ('booting', 'unknown'):
        return 'wait'
    starts = role_state.get('starts', [])
    fails = [t for t in role_state.get('failures', []) if now - t < FAIL_WINDOW]
    if role_state.get('gave_up') or len(fails) >= MAX_FAILS:
        return 'gave-up'
    if starts and now - max(starts) < MIN_GAP:
        return 'rate-limited'
    return 'restart'


def parse_oom(text):
    """[(HH:MM:SS, scope)] for the OOM-kill lines of a `journalctl` dump; no unit name, host or message text is kept."""
    out = []
    for line in text.splitlines():
        low = line.lower()
        if 'killed by the oom killer' not in low and 'oom-kill' not in low:
            continue
        m = re.search(r'\b(\d\d:\d\d:\d\d)\b', line)
        out.append((m.group(1) if m else '?', 'emulator scope' if ('emulator' in low or 'qemu' in low) else 'other'))
    return out


def mem_limit_kib():
    try:
        mb = int(os.environ.get(MEM_LIMIT_ENV, ''))
        if mb > 0:
            return mb * 1024
    except ValueError:
        pass
    return MEM_LIMIT_GB * 1024 * 1024


class Footprints(dict):
    """{avd: GPU KiB, or None = unknown (unreadable fdinfo)}; .rss = {avd: RssAnon KiB or None = unreadable};
    .ports = {avd: {console ports in the qemu cmdline}}."""
    ports = None
    rss = None


def parse_footprints(text):
    """Footprints from FOOTPRINT_SCRIPT output, or None when it is incomplete (no END) or malformed."""
    out, done = Footprints(), False
    out.ports, out.rss = {}, {}
    for line in text.splitlines():
        line = line.strip()
        if line == 'END':
            done = True
            continue
        m = re.fullmatch(r'FP (\S+) (-|[0-9]+) ([0-9]+|\?) ([0-9]+|\?)', line)
        if not m:
            return None
        avd, port, kib, rss = m.groups()
        prev = out.get(avd, 0)
        out[avd] = None if (kib == '?' or prev is None) else prev + int(kib)
        prev = out.rss.get(avd, 0)
        out.rss[avd] = None if (rss == '?' or prev is None) else prev + int(rss)
        out.ports.setdefault(avd, set())
        if port != '-':
            out.ports[avd].add(int(port))
    return out if done else None


def gb(kib):
    return f'{kib / 1048576:.1f}'


def role_lock_dir(role):
    lockdir = pathlib.Path(os.environ.get('SEGNO_LOCK_DIR') or '/tmp')
    return lockdir / ('segno-device.lock' if role == devices.PRIMARY else f'segno-device-{role}.lock')


# ---- side effects (injectable for tests) -------------------------------------------------------------------------------

class Env:
    """Real probes, SSH and clock. Tests replace it with a fake."""

    def target(self, role):
        return devices.resolve(role)

    def listed(self, target):
        """The serial's state in `adb devices`; None = the server answered (rc 0, device list header) and the serial is not in it;
        'unreachable' = timeout, rc != 0 or no list; 'error' = adb itself could not run here. Only None means down."""
        try:
            r = target.adb('devices', timeout=10, text=True)
        except subprocess.TimeoutExpired:
            return 'unreachable'
        except (subprocess.SubprocessError, OSError, devices.DeviceError):
            return 'error'
        if r.returncode != 0 or 'List of devices' not in r.stdout:
            return 'unreachable'
        for line in r.stdout.splitlines():
            parts = line.split()
            if len(parts) >= 2 and parts[0] == target.serial:
                return parts[1]
        return None

    def boot_completed(self, target):
        try:
            r = target.adb('shell', 'getprop', 'sys.boot_completed', timeout=10, text=True)
        except (subprocess.SubprocessError, OSError, devices.DeviceError):
            return None
        return r.stdout.strip() if r.returncode == 0 else None

    def lock_held(self, role):
        """True when the role's with-lock device lock is held by a live process (or cannot be told: then held)."""
        d = role_lock_dir(role)
        if not d.exists():
            return False
        try:
            pid = int((d / 'pid').read_text().strip())
        except OSError:
            try:
                return time.time() - d.stat().st_mtime < LOCK_YOUNG
            except OSError:
                return False
        except ValueError:
            return True
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return False
        except (PermissionError, OverflowError, OSError):
            return True
        return True

    def start(self, alias, script, timeout=SSH_TIMEOUT):
        """Run the role's start script on <dev-host>; rc (124 = timed out). The script nohups the emulator and returns."""
        cmd = ['ssh', '-n', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=15', '-o', 'ServerAliveInterval=15',
               '-o', 'ServerAliveCountMax=2', alias, f'{script} >/dev/null 2>&1 </dev/null']
        try:
            return subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout).returncode
        except subprocess.TimeoutExpired:
            return 124
        except OSError:
            return 127

    def oom_kills(self, alias, since, timeout=OOM_TIMEOUT):
        """Read-only: OOM kills in the dev host's USER journal since `since` (epoch): [(HH:MM:SS, 'emulator scope' | 'other')], or
        None when it could not be read. Fixed remote command (only digits interpolated); nothing but time and scope leaves here."""
        stamp = time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(int(since)))
        cmd = ['ssh', '-n', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=15', alias,
               f"journalctl --user --since '{stamp}' -q --no-pager"]
        try:
            r = subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout, errors='replace')
        except (subprocess.SubprocessError, OSError):
            return None
        if r.returncode != 0:
            return None
        return parse_oom(r.stdout)

    def footprints(self, alias, timeout=FOOTPRINT_TIMEOUT):
        """Read-only: {avd: GPU KiB} on <dev-host> (one SSH call), or None when it could not be read."""
        cmd = ['ssh', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10', alias, 'timeout 20 sh -s']
        try:
            r = subprocess.run(cmd, input=FOOTPRINT_SCRIPT, capture_output=True, text=True, timeout=timeout, errors='replace')
        except (subprocess.SubprocessError, OSError):
            return None
        return parse_footprints(r.stdout) if r.returncode == 0 else None

    def stop(self, alias, serial, timeout=STOP_TIMEOUT):
        """`adb -s <serial> emu kill` on <dev-host>; rc (124 = timed out). serial is validated by the caller."""
        cmd = ['ssh', '-n', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=15', alias,
               f'timeout 20 ~/android-sdk/platform-tools/adb -s {serial} emu kill >/dev/null 2>&1 </dev/null']
        try:
            return subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout).returncode
        except subprocess.TimeoutExpired:
            return 124
        except OSError:
            return 127

    def lock_stale(self, d):
        """with-lock's holder_stale: the holder pid is gone (ESRCH only; EPERM = alive), or there is no pid file and the lock dir
        is over 2 minutes old (a holder that died between mkdir and writing its pid)."""
        try:
            pid = int((d / 'pid').read_text().strip())
        except OSError:
            try:
                return time.time() - d.stat().st_mtime > LOCK_YOUNG
            except OSError:
                return False
        except ValueError:
            return False
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return True
        except (PermissionError, OverflowError, OSError):
            return False
        return False

    def take_role_lock(self, role):
        """Take the role's with-lock lock without waiting (mkdir + pid + token); a token, or None when it is held. A lock whose
        holder is dead is recovered with with-lock's protocol (mutex dir `<lock>.recover`, staleness re-checked under it, rename to
        a tombstone, mkdir); then self.stale_recovered is True. A live lock is never taken."""
        d = role_lock_dir(role)
        self.stale_recovered = False
        try:
            d.mkdir()
        except OSError:
            if not self.lock_stale(d):
                return None
            rec = d.with_name(d.name + '.recover')
            try:
                rec.mkdir()
            except OSError:
                try:
                    if time.time() - rec.stat().st_mtime > 60:
                        shutil.rmtree(rec, ignore_errors=True)   # the recoverer died
                except OSError:
                    pass
                return None
            try:
                if not self.lock_stale(d):
                    return None
                tomb = d.with_name(f'{d.name}.stale.{os.getpid()}.{random.randrange(10**6)}')
                try:
                    d.rename(tomb)
                    shutil.rmtree(tomb, ignore_errors=True)
                    d.mkdir()
                except OSError:
                    return None
                self.stale_recovered = True
            finally:
                shutil.rmtree(rec, ignore_errors=True)
        token = f'{os.getpid()}-watchdog-{int(time.time())}'
        try:
            (d / 'pid').write_text(f'{os.getpid()}\n'); (d / 'token').write_text(token + '\n')
        except OSError:
            self.release_role_lock(role, None, force=True)
            return None
        return token

    def release_role_lock(self, role, token, force=False):
        d = role_lock_dir(role)
        try:
            if not force and (d / 'token').read_text().strip() != token:
                return
            for f in ('pid', 'token'):
                try:
                    (d / f).unlink()
                except FileNotFoundError:
                    pass
            d.rmdir()
        except OSError:
            pass

    def now(self):
        return time.time()

    def sleep(self, seconds):
        time.sleep(seconds)


class Watchdog:
    def __init__(self, env=None, dry_run=False, quiet_missing_alias=False, out=print, wait=True, gpu=None):
        self.env, self.dry_run, self.quiet_missing_alias, self.out, self.wait = env or Env(), dry_run, quiet_missing_alias, out, wait
        self.gpu = wait if gpu is None else gpu   # GPU restarts need the boot wait: never in --no-wait / --kick
        self.state_path = report_dir() / 'emulator-watchdog.state.json'
        self.log_path = report_dir() / 'emulator-watchdog.log'
        self.state_corrupt = False
        self.state = self._load()

    def marker(self, role):
        return report_dir() / f'emulator-watchdog.{role}.needs-owner'

    # state and log
    def _load(self):
        """The saved state; a file that exists but cannot be read/parsed sets state_corrupt (then nothing is restarted)."""
        try:
            data = json.loads(self.state_path.read_text())
        except FileNotFoundError:
            return {}
        except (OSError, ValueError):
            self.state_corrupt = True
            return {}
        if not isinstance(data, dict):
            self.state_corrupt = True
            return {}
        return {k: v for k, v in data.items() if isinstance(v, dict)}

    def _save(self):
        """True when the state is on disk (or this is a dry run). False = not saved: callers must not restart."""
        if self.dry_run:
            return True
        if self.state_corrupt:
            return False   # never overwrite an unreadable file: its restart history is unknown
        try:
            self.state_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.state_path.with_suffix('.tmp')
            tmp.write_text(json.dumps(self.state, indent=1, sort_keys=True) + '\n'); tmp.replace(self.state_path)
            return True
        except OSError:
            return False

    def log(self, role, message, key=None):
        """One log line per event; with `key`, only when the role's last logged key differs (no repeated lines per pass)."""
        rs = self.state.setdefault(role, {})
        if key is not None and rs.get('logged') == key:
            return
        if key is not None:
            rs['logged'] = key
        line = f'{time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime(self.env.now()))} {role}: {message}'
        self.out(('DRY-RUN ' if self.dry_run else '') + line)
        if self.dry_run:
            return
        try:
            self.log_path.parent.mkdir(parents=True, exist_ok=True)
            if self.log_path.exists() and self.log_path.stat().st_size > LOG_MAX:
                self.log_path.replace(self.log_path.with_name(self.log_path.name + '.1'))
            with self.log_path.open('a') as f:
                f.write(line + '\n')
        except OSError:
            pass

    # one role
    def watched(self, roles=None):
        """[(role, target)] for the watched roles that are configured on an explicit (remote) adb server."""
        out = []
        for role in roles or DEVHOST_ROLES:
            if role not in DEVHOST_ROLES:
                raise ValueError(f'{role} is not a dev-host role (watched: {", ".join(DEVHOST_ROLES)})')
            try:
                target = self.env.target(role)
            except devices.DeviceError as e:
                if 'not configured' in str(e):
                    continue
                raise
            if target.server:
                out.append((role, target))
        return out

    def probe(self, target):
        listed = self.env.listed(target)
        boot = self.env.boot_completed(target) if listed == 'device' else None
        return classify(listed, boot), listed

    def _mark_gave_up(self, role):
        try:
            self.marker(role).parent.mkdir(parents=True, exist_ok=True)
            self.marker(role).write_text('emulator-watchdog gave up on this role; remove this file to let it try again\n')
            return True
        except OSError:
            return False

    def _clear_gave_up(self, role):
        try:
            self.marker(role).unlink()
        except OSError:
            pass

    def oom_line(self, role, alias, rs, now):
        """One log line saying whether the dev host's OOM killer fired since this role was last seen up (read-only journalctl)."""
        kills = self.env.oom_kills(alias, rs.get('last_ok') or now - FAIL_WINDOW)
        if kills is None:
            self.log(role, 'could not read the dev host journal for oom-kills')
        elif not kills:
            self.log(role, 'no oom-kill on <dev-host> since the role was last seen up')
        else:
            t, scope = kills[-1]
            self.log(role, f'oom-kill on <dev-host> at {t} ({scope})' + (f'; {len(kills)} in total' if len(kills) > 1 else ''))

    def check(self, role, target, wait=None):
        """One pass for one role. Returns True when the role is up at the end."""
        wait = self.wait if wait is None else wait
        now = self.env.now()
        rs = self.state.setdefault(role, {})
        state, listed = self.probe(target)
        if state != 'unknown':
            rs.pop('unknown_since', None)
        if state == 'up':
            if (rs.get('failures') or rs.get('booting_since') or rs.get('pending') or rs.get('gave_up')
                    or rs.get('logged') not in (None, 'up')):
                self.log(role, 'up', key='up')
            rs['failures'] = []; rs['last_ok'] = now
            rs.pop('booting_since', None); rs.pop('pending', None); rs.pop('gave_up', None); rs.pop('marked', None)
            if not self.dry_run:
                self._clear_gave_up(role)
            rs['starts'] = [t for t in rs.get('starts', []) if now - t < FAIL_WINDOW]
            return True
        if state == 'booting':
            since = rs.setdefault('booting_since', now)
            if now - since > BOOT_STUCK:
                self.log(role, f'still booting ({listed or "not listed"}) after {int((now - since) / 60)} min; not restarting a '
                         'booting emulator: needs the owner', key='stuck')
            else:
                self.log(role, f'booting ({listed}); waiting, no restart', key='booting')
            return False
        if state == 'unknown':
            since = rs.setdefault('unknown_since', now)
            if now - since > UNKNOWN_STUCK:
                self.log(role, f'adb not answering for {int((now - since) / 60)} min (server slow/unreachable or adb missing); '
                         'not restarting anything: needs the owner / check the dev host', key='unknown-stuck')
            else:
                self.log(role, f'state unknown: adb {"could not run here (source scripts/lib/env.sh)" if listed == "error" else "server not answering"}; '
                         'not restarting', key='unknown')
            return False
        rs.pop('booting_since', None)
        # a start that was kicked without waiting and never seen up counts as a failed restart once it is old enough to judge
        if rs.get('pending') is not None and now - rs['pending'] >= MIN_GAP:
            rs['failures'] = [t for t in rs.get('failures', []) if now - t < FAIL_WINDOW] + [rs.pop('pending')]
        if rs.get('marked') and not self.marker(role).exists():   # the marker was removed by hand: manual reset
            rs['failures'] = []; rs.pop('marked', None)
        rs['gave_up'] = self.marker(role).exists()
        if len([t for t in rs.get('failures', []) if now - t < FAIL_WINDOW]) >= MAX_FAILS:
            rs['gave_up'] = True
        action = decide(state, rs, now)
        if action == 'gave-up':
            if not rs.get('marked') and not self.dry_run and self._mark_gave_up(role):
                rs['marked'] = True
            self.log(role, f'down; {MAX_FAILS} failed restarts in the last hour: giving up until the marker '
                     f'emulator-watchdog.{role}.needs-owner is removed or the role comes back: needs the owner', key='gave-up')
            return False
        if action == 'rate-limited':
            age = int(now - max(rs['starts']))
            self.log(role, f'down; a restart was started {age} s ago (at most one per {MIN_GAP // 60} min): waiting',
                     key='rate-limited')
            return False
        if self.env.lock_held(role):
            self.log(role, 'down, but its device lock is held by a live process (a test is using it); not restarting',
                     key='lock-held')
            return False
        try:
            alias = ssh_alias()
        except ValueError as e:
            self.log(role, f'down; cannot restart: {e}', key='bad-alias')
            return False
        if alias is None:
            if not self.quiet_missing_alias:
                self.log(role, f'down; cannot restart: no SSH alias configured (set {SSH_KEY} in ~/.segno-dev.properties '
                         f'or ${SSH_ENV})', key='no-alias')
            return False
        try:
            script = start_command(role)
        except ValueError as e:
            self.log(role, f'down; cannot restart: {e}', key='bad-setting')
            return False
        if self.dry_run:
            self.log(role, f'down (not listed); would run {script} on <dev-host>' + (f' and wait up to {BOOT_WAIT} s' if wait else ''))
            return False
        self.oom_line(role, alias, rs, now)
        rs.setdefault('starts', []).append(now)
        rs['pending'] = now
        if not self._save():   # the start time must be on disk before the SSH call: without it the rate limit and give-up are blind
            rs['starts'].pop(); rs.pop('pending', None)
            self.log(role, 'down; cannot record the restart state (reports dir not writable or state file unreadable): '
                     'not restarting', key='no-state')
            return False
        # a fresh adb server can list nothing for a moment, and the journal read sits between the first probe and here:
        # confirm "down" and the free lock once more right before the SSH call
        if self.probe(target)[0] != 'down' or self.env.lock_held(role):
            rs['starts'].pop(); rs.pop('pending', None); self._save()
            self.log(role, 'down at first, not on the second look (or its lock was taken); not restarting', key='recheck')
            return False
        self.log(role, f'down (not listed); restarting with {script} on <dev-host>', key='restarting')
        rc = self.env.start(alias, script, SSH_TIMEOUT if wait else SSH_TIMEOUT_NOWAIT)
        if rc != 0:
            self.log(role, f'start script failed (rc={rc}); still waiting for the emulator' if wait else
                     f'start script failed (rc={rc})', key='restarting')
        if not wait:
            self._save(); return False
        if self._boot_wait(target, now):
            self.log(role, f'restarted: up after {int(self.env.now() - now)} s', key='up')
            rs['failures'] = []; rs.pop('pending', None)
            self._save()
            return True
        rs.pop('pending', None)
        rs['failures'] = [t for t in rs.get('failures', []) if now - t < FAIL_WINDOW] + [now]
        n = len(rs['failures'])
        if n >= MAX_FAILS:
            rs['gave_up'] = True
            if self._mark_gave_up(role):
                rs['marked'] = True
            self.log(role, f'restart failed: not up after {BOOT_WAIT} s; {n} failed restarts in the last hour: giving up until '
                     f'the marker emulator-watchdog.{role}.needs-owner is removed or the role comes back: needs the owner', key='gave-up')
        else:
            self.log(role, f'restart failed: not up after {BOOT_WAIT} s (failure {n}/{MAX_FAILS} this hour)', key=f'failed-{n}')
        self._save()
        return False

    def _boot_wait(self, target, since):
        deadline = since + BOOT_WAIT
        while self.env.now() < deadline:
            self.env.sleep(POLL)
            if self.probe(target)[0] == 'up':
                return True
        return False

    # memory footprint (EM-1b/EM-1c)
    def read_footprints(self):
        """{avd: KiB}, None (read failed = unknown) or 'no-alias'."""
        try:
            alias = ssh_alias()
        except ValueError:
            alias = None
        if alias is None:
            return 'no-alias'
        return self.env.footprints(alias)

    def _gpu_log(self, role, event, message):
        """Log at most every GPU_LOG_EVERY per role, and whenever the event changes; otherwise only print (--once)."""
        rs, now = self.state.setdefault(role, {}), self.env.now()
        if rs.get('gpu_event') != event or now - rs.get('gpu_logged_at', 0) >= GPU_LOG_EVERY:
            rs['gpu_event'], rs['gpu_logged_at'] = event, now
            self.log(role, message)
        else:
            self.out(f'{"DRY-RUN " if self.dry_run else ""}{role}: {message}')

    def gpu_check(self, role, target, fps):
        """For a role that is up: restart it when its memory footprint is over the limit and it is idle. True = up at the end."""
        if fps == 'no-alias':
            return True
        now, rs, limit = self.env.now(), self.state.setdefault(role, {}), mem_limit_kib()
        kib, why, gkib, rkib = None, 'read failed', 0, 0
        try:
            avd, script = avd_name(role), start_command(role)
        except ValueError as e:
            self._gpu_log(role, 'bad-setting', f'memory not checked; cannot restart: {e}')
            return True
        if fps is not None:
            m = re.fullmatch(r'emulator-([0-9]+)', target.serial or '')
            if avd not in fps:
                why = 'no emulator process for its AVD'
            elif not m or int(m.group(1)) not in (getattr(fps, 'ports', None) or {}).get(avd, ()):
                why = 'the AVD process does not have this role\'s console port'   # wrong emulator: never a stop
            elif fps[avd] is None:
                why = 'fdinfo not readable'
            elif (getattr(fps, 'rss', None) or {}).get(avd) is None:
                why = 'process memory not readable'
            else:
                gkib, rkib = fps[avd], fps.rss[avd]
                kib = gkib + rkib
        if kib is None:
            self._gpu_log(role, 'unknown', f'memory footprint unknown ({why}); not restarting')
            return True
        lim = gb(limit)
        recheck = rs.pop('gpu_restarted_at', None)   # consumed by the first footprint read after a successful restart
        if recheck is not None and now - recheck >= RESTART_RECHECK:
            recheck = None
        mem = f'memory {gb(kib)} GB (process {gb(rkib)} + GPU {gb(gkib)})'
        if kib <= limit:
            self._gpu_log(role, 'under', f'{mem}, under threshold ({lim} GB)')
            return True
        over = f'{mem}, over {lim} GB'
        fails = [t for t in rs.get('gpu_failures', []) if now - t < FAIL_WINDOW]
        rs['gpu_failures'] = fails
        if recheck:   # restarted successfully, yet still over: that restart did not help
            fails.append(now)
            self._gpu_log(role, f'gpu-still-over-{len(fails)}', f'{over}; still over after the restart {int(now - recheck)} s ago: '
                          f'counted as a failed restart ({len(fails)}/{MAX_FAILS} this hour)')
            self._save()
        if len(fails) >= MAX_FAILS:
            self._gpu_log(role, 'gpu-gave-up', f'{over}; {MAX_FAILS} failed memory restarts in the last hour: not trying again until '
                          'they age out: needs the owner')
            return True
        starts = rs.get('starts', [])
        if starts and now - max(starts) < MIN_GAP:
            self._gpu_log(role, 'over-rate', f'{over}; a restart was started {int(now - max(starts))} s ago '
                          f'(at most one per {MIN_GAP // 60} min): waiting')
            return True
        try:
            alias = ssh_alias()
        except ValueError:
            alias = None
        if alias is None or not _SERIAL.fullmatch(target.serial or ''):
            self._gpu_log(role, 'over-cannot', f'{over}; cannot restart (no SSH alias or not an emulator serial)')
            return True
        if self.dry_run:
            if self.env.lock_held(role):
                self._gpu_log(role, 'over-busy', f'{over}, waiting for idle')
            else:
                self._gpu_log(role, 'over', f'{over} and idle; would stop it (adb emu kill on <dev-host>) and restart it')
            return True
        token = self.env.take_role_lock(role)
        if token is None:
            self._gpu_log(role, 'over-busy', f'{over}, waiting for idle')
            return True
        if getattr(self.env, 'stale_recovered', False):
            self.log(role, 'stale lock recovered (its holder process was gone); lock is now held by the watchdog')
        try:
            return self._gpu_restart(role, target, rs, alias, over, now, script)
        finally:
            self.env.release_role_lock(role, token)

    def _gpu_restart(self, role, target, rs, alias, over, now, script):
        rs.setdefault('starts', []).append(now)
        rs['pending'] = now
        if not self._save():
            rs['starts'].pop(); rs.pop('pending', None)
            self._gpu_log(role, 'over-no-state', f'{over}; cannot record the restart state: not restarting')
            return True
        self._gpu_log(role, 'gpu-restart', f'{over} and idle; stopping and restarting it')
        rc = self.env.stop(alias, target.serial)
        deadline, gone = self.env.now() + STOP_WAIT, False
        while True:
            if self.probe(target)[0] == 'down':
                gone = True
                break
            if self.env.now() >= deadline:
                break
            self.env.sleep(POLL)
        if not gone:
            rs.pop('pending', None)   # `starts` stays: a failed stop is rate-limited like any restart
            rs['gpu_failures'] = rs.get('gpu_failures', []) + [now]
            self._gpu_log(role, f'gpu-stop-failed-{len(rs["gpu_failures"])}', f'{over}; stop did not take effect (rc={rc}, still '
                          f'listed after {STOP_WAIT} s): memory-restart failure {len(rs["gpu_failures"])}/{MAX_FAILS} this hour')
            self._save()
            return self.probe(target)[0] == 'up'
        rc = self.env.start(alias, script, SSH_TIMEOUT)
        if rc != 0:
            self.log(role, f'start script failed (rc={rc}); still waiting for the emulator')
        if self._boot_wait(target, self.env.now()):   # the full boot window, whatever the stop and start took
            rs.pop('pending', None); rs['last_ok'] = rs['gpu_restarted_at'] = self.env.now()
            self._gpu_log(role, 'gpu-restarted', f'restarted after the memory threshold: up after {int(self.env.now() - now)} s')
            self._save()
            return True
        rs.pop('pending', None)
        rs['failures'] = [t for t in rs.get('failures', []) if now - t < FAIL_WINDOW] + [now]
        rs['gpu_failures'] = rs.get('gpu_failures', []) + [now]
        self._gpu_log(role, 'gpu-boot-failed', f'memory restart failed: not up after {BOOT_WAIT} s (memory-restart failure '
                      f'{len(rs["gpu_failures"])}/{MAX_FAILS} this hour); the down-role path takes over')
        self._save()
        return False

    def run_once(self, roles=None):
        ok = True
        watched = self.watched(roles)
        fps = self.read_footprints() if self.gpu and watched else 'no-alias'
        for role, target in watched:
            up = self.check(role, target)
            if up and self.gpu:
                up = self.gpu_check(role, target, fps)
            ok = ok and up
            self.out(f'{"DRY-RUN " if self.dry_run else ""}{role}: {"up" if up else "not up"}')
        self._save()
        return ok


class Lock:
    """flock on the watchdog lock file: released by the kernel when the holder dies (no stale locks)."""

    def __init__(self, path=None):
        self.path = path or lock_file()
        self.fd = None

    def acquire(self, wait):
        """wait: seconds to wait (0 = one try). True when held."""
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.fd = os.open(self.path, os.O_CREAT | os.O_RDWR, 0o644)
        deadline = time.monotonic() + wait
        while True:
            try:
                fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return True
            except BlockingIOError:
                if time.monotonic() >= deadline:
                    os.close(self.fd); self.fd = None
                    return False
                time.sleep(1)

    def release(self):
        if self.fd is not None:
            os.close(self.fd); self.fd = None


def _terminate(signum, frame):
    raise SystemExit(128 + signum)   # unwinds through the `finally` blocks: the role lock and the flock are released


def install_signal_handlers():
    """SIGTERM/SIGHUP exit through the normal cleanup. Returns the previous handlers (for tests)."""
    return {s: signal.signal(s, _terminate) for s in (signal.SIGTERM, signal.SIGHUP)}


def main(argv=None, env=None):
    old = install_signal_handlers()
    try:
        return _main(argv, env)
    finally:
        for sig, h in old.items():
            signal.signal(sig, h)


def _main(argv=None, env=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument('--once', action='store_true', help='one pass; exit 0 all up, 1 something still down')
    mode.add_argument('--loop', nargs='?', type=int, const=120, metavar='SECONDS', help='pass every SECONDS (default 120)')
    mode.add_argument('--kick', metavar='ROLE', help='one pass for ROLE if no other watchdog is acting (with-lock.sh, detached)')
    p.add_argument('--no-wait', action='store_true', help='kick a needed restart but do not wait for boot; never wait for a held watchdog lock (run_suite preflight)')
    p.add_argument('--role', action='append', choices=sorted(DEVHOST_ROLES), help='limit --once to these roles')
    p.add_argument('--dry-run', action='store_true', help='probe and print what would happen; no SSH, no writes')
    a = p.parse_args(argv)
    if a.loop is not None and a.loop < 10:
        p.error('--loop needs at least 10 seconds')
    roles = [a.kick] if a.kick else a.role
    if a.kick and a.kick not in DEVHOST_ROLES:
        return 0   # not a dev-host role: nothing to do (with-lock never fails a claim because of the kick)
    if a.kick:
        try:
            os.setsid()   # out of the claimer's process group: a TERM to a suite stage must not cut a restart short
        except OSError:
            pass
        try:
            if ssh_alias() is None:
                return 0   # silently: unit tests and machines without the alias must not write the log
        except ValueError:
            pass
    lock = Lock()
    try:
        if a.loop is not None:
            Watchdog(env, a.dry_run).log('watchdog', f'loop started (every {a.loop} s, pid {os.getpid()})')
            while True:
                if a.dry_run or lock.acquire(wait=HOLD_WAIT):
                    try:
                        Watchdog(env, a.dry_run, out=lambda s: None).run_once()
                    except Exception as e:   # the loop must outlive any one bad pass; the log says the type only
                        Watchdog(env, a.dry_run).log('watchdog', f'pass failed: {type(e).__name__}', key=f'err:{type(e).__name__}')
                    finally:
                        lock.release()
                time.sleep(a.loop)
        if not a.dry_run and not lock.acquire(wait=0 if (a.kick or a.no_wait) else HOLD_WAIT):
            if a.kick:
                return 0   # another watchdog is on it
            if a.no_wait:
                print('emulator-watchdog: another watchdog is acting (restart in flight); not waiting')
                return 1
            print('emulator-watchdog: another watchdog held the lock too long', file=sys.stderr)
            return 1
        if a.once:
            try:
                if ssh_alias() is None:
                    print(f'note: no SSH alias configured ({SSH_KEY} in ~/.segno-dev.properties or ${SSH_ENV}); a down role cannot be restarted')
            except ValueError as e:
                print(f'note: {e}')
        try:
            ok = Watchdog(env, a.dry_run, quiet_missing_alias=bool(a.kick), wait=not a.no_wait, gpu=not (a.kick or a.no_wait),
                          out=(lambda s: None) if a.kick else print).run_once(roles)
        finally:
            lock.release()
        return 0 if ok else 1
    except (devices.DeviceError, ValueError) as e:
        print(f'emulator-watchdog: {e}', file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        return 130


if __name__ == '__main__':
    sys.exit(main())
