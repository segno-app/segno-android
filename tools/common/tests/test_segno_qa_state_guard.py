"""QA-Segno is shared state (docs/rules/devices.md): an androidTest that signs in to QA-Segno declares the
`SegnoQaState` rule, which records the live queue and resume points, checks the baseline and restores them on every exit.
Static scans only (no device, no QA-Segno):

  - every androidTest file that calls `SegnoQa.signIn` declares `SegnoQaState(` as a `@get:Rule`, except the Segno
    Connect tests, which run against a local Segno started by tools/segno-connect-client/handover.py;
  - the rule is declared outermost (`order = 0`) where the class has other rules, so it wraps the Compose rule too;
  - the rule never prints the login's URL, user, password or token: whole-file scans of its templates and uses, no
    exception message or cause in any text;
  - its restore edits only after pausing, letting the app's commands finish, signing the app out and checking that no
    player is present and no lease is held, and only when no cut-off test body still runs; every switch and edit first
    reads again that no player is present, and every edit that the test queue is live; the switch back and the jump
    wait for no player present and run also when an edit failed;
  - no queue is ever created on QA-Segno (the 20-queue cap deletes the oldest, api-v1 §7.8): the rule itself sends only
    `pause`/`switch`/`jump` and the edits `remove`/`append`, and a file with a QA-Segno test never uses an app control
    that creates one (Play, Best of, album or playlist play, shuffle, a track tap, New queue and its `NEW_QUEUE`
    command, a station start, clearing or replacing the player's items, the `load…`/`newQueue` commands) outside its
    fake-server tests: helpers and
    `@Before` count, and only a test body that starts a fake server is left out; its queue is the rule's fixed test
    queue (`useTestQueue`);
  - the app never clears its session player on a sign-out or a session swap (while Connect is active that empties the
    live queue on Segno, `/live/edit remove` of every row), and calls the player's New queue (`new`) only from the
    `NEW_QUEUE` session command;
  - the Segno Connect tests (local Segno, they change Connect state on purpose) refuse a non-loopback login;
  - the queue ids in the rule and in devices.md's baseline are the same.
Run: python3 -m unittest discover -s tools/common/tests"""
import pathlib, re, unittest

REPO = pathlib.Path(__file__).resolve().parents[3]
ANDROID_TEST = REPO / 'app' / 'src' / 'androidTest' / 'kotlin' / 'io' / 'github' / 'segno_app' / 'android'
RULE = ANDROID_TEST / 'SegnoQaState.kt'
DEVICES_MD = REPO / 'docs' / 'rules' / 'devices.md'
QUEUE_ID = re.compile(r'\bq_[A-Za-z0-9_-]{12}\b')
# App controls that make Segno create a queue (`load`, `new`, a station start) or change the live one (clearing or replacing
# the player's items) when Segno Connect owns the queue.
CREATES_QUEUE = re.compile(
    r'\b(?:clearMediaItems|setMediaItems?|removeMediaItems?|replaceMediaItems?|loadSongs|loadAlbum|loadArtist|'
    r'loadPlaylist|loadStation|newQueue)\(|'
    r'::(?:clearMediaItems|setMediaItems?|removeMediaItems?|replaceMediaItems?)\b|'
    r'\bLiveAction\.(?:Load|Clear)\b|\b(?:START_STATION|NEW_QUEUE)\b|'
    r'"(?:menuPlay|menuPlayFromStart|menuBestOf|menuNewest|menuShuffle|menuResume|playAlbum|pinnedPlayAlbum|playPlaylist|'
    r'shufflePlaylist|stationRow-|track-|playlist-track-|newQueue|queueNewRow)')
PLAYBACK_SERVICE = REPO / 'app' / 'src' / 'main' / 'kotlin' / 'io' / 'github' / 'segno_app' / 'android' / 'playback' / 'PlaybackService.kt'
CONNECT_BASE = ANDROID_TEST / 'ConnectDeviceTestBase.kt'
HANDOVER = REPO / 'tools' / 'segno-connect-client' / 'handover.py'
# A test body that starts one of these runs against a fake server, not QA-Segno.
FAKE_SERVER = re.compile(r'\b(?:FakeSegno\w*|MockWebServer)\b')
LOOPBACK = ('10.0.2.2', '127.0.0.1', 'localhost', '::1')
# Local Segno (handover.py --qa-file), whose tests change Connect state on purpose.
LOCAL_SEGNO = {'ConnectDeviceTestBase.kt'}
# Tests that change an account's live queue on purpose, so they run only with `--qa-file` against a test account
# of their own, never the shared baseline account (docs/rules/devices.md).
OWN_ACCOUNT = {'DjEditQaDeviceTest.kt'}
SECRET = re.compile(r'\b(?:login|base|token|password|url)\b')
# The only places (string literals blanked) the rule may name them.
ALLOWED_USES = (
    r'val login = SegnoQa\.login\(\)', r'\bApi\(login\)', r'class Api\(private val login: SegnoQa\.Login\)',
    r'val base = login\.url\.trimEnd\(', r'var token: String\? = null', r'\.put\("", login\.user\)\.put\("", login\.password\)',
    r'token = answer\?\.optString\(""\)', r'if \(token != null\) .*token = null', r'token\?\.let \{ c\.setRequestProperty\("", ""\) \}',
    r'URL\(base \+ path\)',
)


def code_lines(path):
    """(number, line) without comment-only lines."""
    for n, line in enumerate(path.read_text(errors='replace').splitlines(), 1):
        if not line.lstrip().startswith(('#', '//', '*', '/*')):
            yield n, line


def call_args(code, call):
    """The argument text of every [call] in [code], parentheses matched (multi-line calls included)."""
    at = code.find(call)
    while at >= 0:
        depth, i = 1, at + len(call)
        while depth and i < len(code):
            depth += {'(': 1, ')': -1}.get(code[i], 0)
            i += 1
        yield code[at + len(call):i - 1]
        at = code.find(call, i)


def blank(code, strings=True):
    """[code] with its comments (and with [strings] the insides of its string and char literals) as spaces: the same
    length and lines, so offsets match the original. String templates holding quotes are not handled (none in tests)."""
    out, i, n = [], 0, len(code)
    spaces = lambda text: re.sub(r'[^\n]', ' ', text)
    while i < n:
        if code.startswith('//', i):
            j = code.find('\n', i)
            j = n if j < 0 else j
            out.append(spaces(code[i:j]))
        elif code.startswith('/*', i):
            j = code.find('*/', i + 2)
            j = n if j < 0 else j + 2
            out.append(spaces(code[i:j]))
        elif code.startswith('"""', i):
            j = code.find('"""', i + 3)
            j = n if j < 0 else j + 3
            out.append('"""' + spaces(code[i + 3:j - 3]) + '"""' if strings else code[i:j])
        elif code[i] in '"\'':
            quote, j = code[i], i + 1
            while j < n and code[j] not in (quote, '\n'):
                j += 2 if code[j] == '\\' else 1
            j = min(j + 1, n)
            out.append(quote + spaces(code[i + 1:j - 1]) + code[j - 1] if strings else code[i:j])
        else:
            j = i + 1
            out.append(code[i])
        i = j
    return ''.join(out)


TEST_FUN = re.compile(r'@Test\b(?:\s*\([^)]*\))?(?:\s*@[\w.]+(?:\s*\([^)]*\))?)*\s*'
                      r'(?:(?:public|internal|private|open|override)\s+)*fun\s+(\w+)\s*\(')


def test_bodies(code):
    """(name, start, end) of every `@Test` function body in [code] (comments and strings blanked, see [blank]): braces
    matched, annotation arguments, other annotations and parameter lists over several lines included."""
    for m in TEST_FUN.finditer(code):
        depth, i = 1, m.end()
        while depth and i < len(code):
            depth += {'(': 1, ')': -1}.get(code[i], 0)
            i += 1
        start = code.find('{', i)
        if start < 0:
            continue
        depth, j = 1, start + 1
        while depth and j < len(code):
            depth += {'{': 1, '}': -1}.get(code[j], 0)
            j += 1
        yield m.group(1), start + 1, j - 1


def segno_qa_code(text):
    """What a QA-Segno run of [text] can execute: all of it (helpers, `@Before`, rules, the QA-Segno tests) without
    comments, minus the bodies of its fake-server `@Test` functions (they start a fake server and do not sign in to
    QA-Segno). A body without its own sign-in still counts (it may sign in in `@Before` or a helper). String
    literals stay (test tags are matched in them)."""
    code, bare = blank(text, strings=False), blank(text)
    for _, start, end in sorted(test_bodies(bare), key=lambda span: -span[1]):
        body = code[start:end]
        if FAKE_SERVER.search(body) and 'SegnoQa.signIn(' not in body:
            code = code[:start] + re.sub(r'[^\n]', ' ', code[start:end]) + code[end:]
    return code


def function(code, name):
    """The text of `fun name(`, at any indentation, up to the next line at the same or a lesser one (its closing brace or
    the next declaration; a `)` closing a parameter list does not end it)."""
    start = code.index(f'fun {name}(')
    line = code.rfind('\n', 0, start) + 1
    indent = len(code[line:start]) - len(code[line:start].lstrip(' \t'))
    end = re.compile(r'\n[ \t]{0,%d}[^\s)]' % indent).search(code, start)
    return code[start:end.start()] if end else code[start:]


def args_split(args):
    """Top-level arguments (commas inside parentheses, braces and string literals do not split)."""
    out, depth, current, quoted = [], 0, '', False
    for i, ch in enumerate(args):
        if ch == '"' and (i == 0 or args[i - 1] != '\\'):
            quoted = not quoted
        if not quoted:
            depth += {'(': 1, '{': 1, '[': 1, ')': -1, '}': -1, ']': -1}.get(ch, 0)
            if ch == ',' and depth == 0:
                out.append(current); current = ''; continue
        current += ch
    return [a for a in out + [current] if a.strip()]


class SegnoQaStateGuard(unittest.TestCase):
    def test_segno_qa_tests_declare_the_rule(self):
        users = [f for f in sorted(ANDROID_TEST.rglob('*.kt'))
                 if any('SegnoQa.signIn(' in line for _, line in code_lines(f))]
        self.assertTrue(users, 'no androidTest signs in to QA-Segno: is the scan still pointing at the right folder?')
        for f in users:
            if f.name in LOCAL_SEGNO | OWN_ACCOUNT:
                continue
            text = '\n'.join(line for _, line in code_lines(f))
            with self.subTest(file=f.name):
                self.assertRegex(text, r'@get:Rule(?:\([^)]*\))?\s+val\s+\w+\s*=\s*SegnoQaState\b',
                                 f'{f.name} signs in to QA-Segno without the SegnoQaState rule (docs/rules/devices.md)')
                if len(re.findall(r'@get:Rule\b', text)) > 1:
                    self.assertRegex(text, r'@get:Rule\(order\s*=\s*0\)\s+val\s+\w+\s*=\s*SegnoQaState\b',
                                     f'{f.name}: SegnoQaState must be the outermost rule (order = 0)')

    def test_the_rule_never_prints_a_credential_or_the_server(self):
        """Whole-file scans (multi-line calls included): the login, the base URL and the token are used only where they must
        be (the request URL, the login body, the Authorization header); no exception message or cause reaches any text."""
        code = '\n'.join(line for _, line in code_lines(RULE))
        self.assertNotRegex(code, r'\.message\b|localizedMessage|printStackTrace|stackTraceToString|initCause',
                            'an exception message or cause may carry the host')
        # String templates never name them.
        for template in re.findall(r'\$\{[^}]*\}|\$[A-Za-z_]\w*', code):
            with self.subTest(template=template):
                self.assertNotRegex(template, SECRET, f'SegnoQaState.kt interpolates {template}')
        # Outside string literals, only the allowed uses name them (so nothing concatenates them into a text).
        for n, line in code_lines(RULE):
            bare = re.sub(r'"(?:[^"\\]|\\.)*"', '""', line)
            if SECRET.search(bare):
                with self.subTest(line=n):
                    self.assertTrue(any(re.search(p, bare) for p in ALLOWED_USES), f'SegnoQaState.kt:{n} uses the login, URL or token')
        # Errors and logs carry one text: no exception passed on as a cause, no Throwable logged.
        for call, max_args in (('AssertionError(', 1), ('QaProblem(', 1), ('Unreachable(', 1), ('Log.i(', 2), ('Log.w(', 2), ('Log.e(', 2)):
            for args in call_args(code, call):
                with self.subTest(call=call, args=args[:60]):
                    self.assertLessEqual(len(args_split(args)), max_args, f'{call} takes a cause or an extra argument')

    def test_restore_sends_nothing_while_a_player_is_present(self):
        """devices.md, "How the restore works": pause, let the app's commands finish, stop and sign the app out,
        wait for no player present and no lease; edits only when all of that worked and only on the verified test queue;
        the switch back and the jump only with no player present, also after a failed edit. The helper that fills the
        test queue needs every step of quiet before its switch and edits."""
        code = blank(RULE.read_text(), strings=False)
        quiet = function(code, 'quiet')
        order = [quiet.index(s) for s in ('api.pause()', 'stopApp()', 'awaitAbsent(', 'return Quiet(all = false', 'awaitNoLease(')]
        self.assertEqual(order, sorted(order))
        self.assertIn('all = problems.size == known', quiet, 'quiet is all right only when no step failed')
        absent = function(code, 'awaitAbsent')
        order = [absent.index(s) for s in ('awaitNoPlayerOnline(', 'Thread.sleep(PRESENT_GRACE_MS)', 'api.live()', 'return true')]
        self.assertEqual(order, sorted(order))
        self.assertGreater(int(re.search(r'PRESENT_GRACE_MS = (\d[\d_]*)L', code).group(1).replace('_', '')), 5000,
                           'more than Segno\'s 5 s presence grace')
        stop = function(code, 'stopApp')
        self.assertLess(stop.index('serial.withLock'), stop.index('signOut()'), 'the app signs out after its commands finished')
        self.assertRegex(stop, r'finally \{\s*runBlocking \{ app\.sessions\.signOut\(\) \}', 'the sign-out runs whatever came before')
        restore = function(code, 'restore')
        order = [restore.index(s) for s in ('awaitTimedOutBodies()', 'quiet(api, problems)', 'if (bodyDone && quiet.all)',
                                            'restoreTestQueue(', 'switchBack(', 'api.record(')]
        self.assertEqual(order, sorted(order))
        self.assertNotRegex(restore[restore.index('restoreTestQueue('):restore.index('switchBack(')], r'return\b|throw\b',
                            'a failed edit must not skip the switch back')
        back = function(code, 'switchBack')
        order = [back.index(s) for s in ('awaitAbsent(', 'liveWithNoPlayer("switch back")', '"switch"',
                                         'liveWithNoPlayer("jump")', '"jump"')]
        self.assertEqual(order, sorted(order))
        # Right before every switch and edit, after the lease wait: a player present means nothing is sent.
        present = function(code, 'liveWithNoPlayer')
        self.assertLess(present.index('.present.isNotEmpty()'), present.index('throw QaProblem('))
        switch = function(code, 'switchTo')
        self.assertLess(switch.index('liveWithNoPlayer('), switch.index('"switch"'))
        self.assertIn('if (target.items.isNotEmpty()) switch.put("index"', back, 'never an index for an empty queue')
        edit = function(code, 'edit')
        self.assertLess(edit.index('liveWithNoPlayer("edit $action").queue?.queueId != TEST_QUEUE_ID'), edit.index('"/api/v1/live/command"'),
                        'edits check the live queue and that no player is present first')
        self.assertIn('?.optString("id") != TEST_QUEUE_ID', edit)
        fill = function(code, 'fillTestQueue')
        order = [fill.index(s) for s in ('quiet(api, problems).all', 'switchTo(', 'replaceSongs(', 'edit(')]
        self.assertEqual(order, sorted(order))

    def test_the_rule_never_creates_a_queue(self):
        code = '\n'.join(line for _, line in code_lines(RULE))
        actions = set(re.findall(r'put\("action",\s*"(\w+)"\)', code))
        ops = set(re.findall(r'put\("op",\s*"(\w+)"\)', code))
        self.assertTrue(actions, 'no commands found: is the scan still matching the rule?')
        self.assertLessEqual(actions, {'pause', 'switch', 'jump', 'edit_remove', 'edit_insert'}, f'the rule sends {actions}')
        self.assertLessEqual(ops, {'remove', 'append'}, f'the rule edits with {ops}')
        self.assertNotRegex(code, r'"(?:load|new|new_queue)"', 'the rule names a queue-creating command')

    def test_segno_qa_tests_never_create_queues(self):
        """devices.md: on QA-Segno a test plays only the rule's test queue (`useTestQueue`), resumed with Play. The whole
        file counts (helpers, `@Before`), except the bodies of its fake-server tests."""
        checked = []
        for f in sorted(ANDROID_TEST.rglob('*.kt')):
            if f.name in LOCAL_SEGNO | OWN_ACCOUNT or f == RULE:
                continue
            code = segno_qa_code(f.read_text())
            if 'SegnoQa.signIn(' not in code:
                continue
            checked.append(f.name)
            for n, line in enumerate(code.splitlines(), 1):
                found = CREATES_QUEUE.search(line)
                with self.subTest(file=f.name, line=n):
                    self.assertIsNone(found, f'{f.name}:{n} creates a queue on QA-Segno ({found and found.group(0)}); '
                                             'use SegnoQaState.useTestQueue (docs/rules/devices.md)')
        # Gp1 is the one such file.
        self.assertIn('Gp1QaGaplessDeviceTest.kt', checked, 'Gp1 not scanned: is the scan still matching?')

    def test_the_scan_reads_kotlin_as_written(self):
        """The scanner itself: multi-line `@Test` headers, braces in strings and comments, helpers kept, fake tests out."""
        text = (
            'class A {\n'
            '    @Before fun setup() { helper() }\n'
            '    @Test(timeout = 1)\n'
            '    @SdkSuppress(minSdkVersion = 1)\n'
            '    fun qa(\n        x: Int = 1,\n    ) {\n'
            '        SegnoQa.signIn(sessions)\n'
            '        val s = "}{" // }\n'
            '        tap("newQueue")\n'
            '    }\n'
            '    @Test fun fake() { FakeSegnoServer().use { player.clearMediaItems() } }\n'
            '    private fun helper() = run { tap("queueNewRow") }\n'
            '}\n')
        bare = blank(text)
        bodies = {name: bare[start:end] for name, start, end in test_bodies(bare)}
        self.assertEqual(set(bodies), {'qa', 'fake'})
        self.assertNotIn('clearMediaItems', bodies['qa'], 'a brace in a string or comment ended the body')
        code = segno_qa_code(text)
        self.assertNotIn('clearMediaItems', code, 'the fake-server test body is left out')
        self.assertIn('"newQueue"', code)
        self.assertIn('"queueNewRow"', code, 'helpers count')
        self.assertEqual(len(code), len(text))
        # A QA-Segno test that signs in in `@Before` (no sign-in of its own, no fake server) still counts.
        before = ('class B {\n'
                  '    @Before fun setup() { SegnoQa.signIn(sessions) }\n'
                  '    @Test fun qa() { tap("menuBestOf") }\n'
                  '}\n')
        self.assertIn('"menuBestOf"', segno_qa_code(before))
        # function(): nested functions (8 spaces) end at their own closing brace, not at the end of the file.
        nested = ('class C {\n    class Api {\n        fun edit(\n            x: Int,\n        ) {\n'
                  '            post()\n        }\n\n        private fun ids() = 1\n    }\n    fun last() {}\n}\n')
        self.assertIn('post()', function(nested, 'edit'))
        self.assertNotIn('ids()', function(nested, 'edit'))
        self.assertNotIn('last()', function(nested, 'edit'))
        self.assertTrue(CREATES_QUEUE.search('SessionCommand(NEW_QUEUE, Bundle.EMPTY)') and CREATES_QUEUE.search('player.newQueue()'))
        self.assertTrue(CREATES_QUEUE.search('tap("newQueue")') and CREATES_QUEUE.search('send(LiveAction.Clear)')
                        and CREATES_QUEUE.search('player.stationCommand(START_STATION, b)') and CREATES_QUEUE.search('run(p::clearMediaItems)'))

    def test_the_app_never_clears_its_session_player_on_a_session_change(self):
        """While Segno Connect is active `player.clearMediaItems()` empties the live queue on
        Segno (`/live/edit remove` of every row) and `player.newQueue()` is `live/command new`; a sign-out or
        a session swap resets the local controller only (`resetLocally`). New queue is sent only by the `NEW_QUEUE` session
        command."""
        code = blank(PLAYBACK_SERVICE.read_text())
        self.assertNotRegex(code, r'\bplayer\.(?:clearMediaItems|removeMediaItems?|setMediaItems?)\(',
                            'PlaybackService empties the session player: with Connect active that changes the live queue')
        new_queue = [line for line in code.splitlines() if re.search(r'\bplayer\.newQueue\(', line)]
        self.assertEqual(1, len(new_queue), 'player.newQueue() is called once, from the NEW_QUEUE session command')
        self.assertIn('== NEW_QUEUE', new_queue[0])
        self.assertGreaterEqual(code.count('resetLocally(controller)'), 2)

    def test_the_connect_tests_run_only_against_a_loopback_segno(self):
        base = function(blank(CONNECT_BASE.read_text(), strings=False), 'setup')
        self.assertLess(base.index('LOOPBACK_HOSTS'), base.index('SegnoQa.signIn('), 'the check comes before the sign-in')
        hosts = set(re.findall(r'"([^"]+)"', re.search(r'val LOOPBACK_HOSTS = setOf\(([^)]*)\)', CONNECT_BASE.read_text()).group(1)))
        self.assertLessEqual(hosts, set(LOOPBACK) | {'[::1]'})
        handover = HANDOVER.read_text()
        check = handover.index("props.get('segno.qa.url')).hostname not in")
        self.assertLess(check, handover.index('bot.login('), 'handover refuses a non-loopback login before signing in')
        for host in LOOPBACK:
            self.assertIn(f"'{host}'", handover[check:check + 200])

    def test_the_queue_baseline_has_one_owner(self):
        # The ids are constants in SegnoQaState; devices.md names the constants, never a copy of the ids.
        self.assertTrue(QUEUE_ID.findall(RULE.read_text()), 'no queue ids in SegnoQaState.kt')
        doc = DEVICES_MD.read_text()
        self.assertEqual(QUEUE_ID.findall(doc), [], 'docs/rules/devices.md copies queue ids; name the SegnoQaState constants')
        for name in ('LIVE_QUEUE_ID', 'TEST_QUEUE_ID', 'QUEUE_IDS', 'BASELINE'):
            self.assertIn(f'`{name}`', doc)

    def test_own_account_tests_say_how_they_run(self):
        doc = DEVICES_MD.read_text()
        for name in sorted(OWN_ACCOUNT):
            with self.subTest(file=name):
                text = (ANDROID_TEST / name).read_text()
                self.assertIn('--qa-file', text, f'{name} does not say it needs a test account of its own')
                self.assertIn(f'`{name.removesuffix(".kt")}`', doc, f'docs/rules/devices.md does not list {name}')


if __name__ == '__main__':
    unittest.main()
