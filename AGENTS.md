# Segno for Android: agent instructions

These rules apply to every agent working in this repository. `CLAUDE.md` imports this file.

## Segno rules

Segno for Android is a client of the Segno music server. A maintainer's own hosts, people and process live in a
gitignored `AGENTS.local.md` next to this file; when it exists, read it too (`CLAUDE.md` imports both).

- **Proportionality.** A hobby project. Build the smallest thing that meets the need; no gold-plating, no
  speculative configurability. Verification is proportional to risk: the change-feed index, the live queue and leases
  (Segno Connect), plays and anything that can lose a listener's state or kept music get tests; the rest gets a
  build, a happy-path test or a look on the emulator.
- **Segno owns derived data.** Accent colours, waveforms, ReplayGain, cover renditions, genres, credits and Auto-DJ
  stations come from Segno; the app does not compute them and keeps no fallback computation. When Segno has no value, show
  a plain default: accent = Segno's `accents.fallback` (built-in `AccentPalette.brand` when the server lists none); no
  waveform = the wavy placeholder line (not animated); no genre line.
- **Device tests guard real risks only.** Keep device tests for gapless, cache/offline and kept music, Android Auto,
  battery, process death and queues/leases. Do not keep tests that only check a workaround or that unit tests already
  cover. Keep the `tools/common/tests` guard lists consistent with the tests that exist.
- **API gaps go to the maintainer.** When the app needs something the Segno API does not offer, do not work around it (no
  client-side reconstruction, no scraping other endpoints). Write the gap down and ask whether Segno should be extended
  or the feature dropped. Small decisions inside the contract: take the simplest option, say it in one line in
  the commit, move on.
- **The contract** is Segno's `api-v1.md` at the Segno tag the app is built against:
  [Segno v0.42.0](https://github.com/segno-app/segno/blob/v0.42.0/docs/api/api-v1.md).
  `api-v1.md §…` in the code and the docs means that file. To move to a newer Segno, change the tag here and in `README.md`,
  never link to `main`. Background: Segno's `docs/api/behaviour-rules.md` at the same tag. Only use features the server lists in `GET /server` `features`.

## Project character

- Segno for Android is a native Android 16 phone app for the Segno server (`api-v1.md`), built with Kotlin, Jetpack
  Compose and Media3.
- The source of truth is `docs/requirements.md`.
- The app's identity is non-negotiable: an accent colour from the artwork (Segno's `accent`), sample-exact gapless
  playback, and an artwork-first dark design. It should be sleek and snappy, with restrained motion.
- Desktop parity means the same product semantics, not the same UI: queues and DJs follow Segno Connect (ADR-017),
  shared with the other Segno apps.
- Prefer platform components (Compose, Media3, AndroidX) over custom infrastructure. Introduce layers, DI frameworks or
  extra modules only when there is a concrete payoff.
- Do not add user settings beyond those listed in `docs/requirements.md` §3a and §3b.

## Roles and handoffs

- Artifacts are the handoff, not chat. Read the named input files and write the named output files. If something isn't in
  a file, the next agent won't know about it.
- Stay inside your role's brief, if you have one. Do not take product decisions; record open product questions in your
  report.
- Technical decisions are recorded as ADRs in `docs/adr/NNN-title.md`, with measured evidence where possible.
- The agent that writes a change never reviews it.
- Product questions go to the maintainer in plain words, never as your own decision.

## Git workflow

- Maintainer flow: the maintainer works directly on `main`; outside contributions come as pull requests against `main`.
  Releases: `docs/releasing.md`. Agents work one after another,
  never two writers at once. (The nightly suite uses its own detached worktree under `$SEGNO_WORK_ROOT/segno-android-wt/`;
  agents do not commit there.)
- Scripts default to `SEGNO_WORK_ROOT=$HOME/Documents`: run `source scripts/lib/env.sh` first (it finds the root from
  this checkout and loads its `segno-env.sh`), or set `SEGNO_WORK_ROOT`.
- Small commits, one slice each; the message names the Segno contract section (`§7.5`) it implements. Commit through
  `scripts/safe-commit.sh` (secret scan).
- Before committing, inspect the staged file names and the diff. Treat unexpected CSV, JSON, log, database, cache,
  benchmark or report files as suspicious until their purpose and contents are verified. Never stage someone else's
  uncommitted changes.
- Don't rewrite history on `main`, tag or release without the maintainer's go.

## Privacy and repository hygiene

- Never commit credentials, server URLs other than placeholders, personal library data, real cover art, or reports derived from a real library.
- Dev logins (`~/.segno-dev.properties`, outside the repo) are read at runtime or test time only. A Segno device token is a credential: it lives only in the app's encrypted storage or in `~/.segno-dev.properties`, never in source, test fixtures, logs, screenshots shown to others, or commit messages.
- Real covers, personal screenshots and other library-derived material belong in git-ignored folders (`design/_local/`, `.local/`, `build/`). Committed tests use a synthetic library and synthetic or generated artwork.
- Logs, error messages and diagnostics must not expose credentials (the device token, the `Authorization` header), server hostnames, or library contents.
- A production Segno is read-only for demos and manual checks: never change its data or settings. Test builds sign in to the test server or a fake server, never to production.
- No build contains a server address, token or dev credentials; every build signs in on its sign-in screen. The release keystore stays outside the repo (`docs/releasing.md`).
- If sensitive data turns up in Git history, stop, don't print it, and report it to the maintainer.

## Android specifics

- minSdk 36 and targetSdk 36, phone first (tablets are checked on the emulator only), dark theme only. Edge-to-edge, predictive back.
- Playback runs in a Media3 `MediaSessionService`/`MediaLibraryService`. UI talks to it through `MediaController`. Never hold the player in a ViewModel.
- Use coroutines and Flow. Do no blocking I/O or bitmap decoding on the main thread. Cancel stale artwork and color work when the subject changes.
- Artwork and track caches are keyed by stable IDs (album or song ID plus size or format), never by credential-bearing URLs.
- Toolchain: `source scripts/lib/env.sh`; devices by role through `scripts/with-lock.sh`. Never wipe an emulator or AVD, never change adb server settings, never uninstall or clear the owner's app ("Segno" `io.github.segno_app.android`; installed over on the primary only); test builds get their own package (`-Psegno.qaApplicationId`) and label. Details: `docs/rules/devices.md`.
- Logging goes through `android.util.Log` with a tag (app and device tests); `core` classes take a `log` callback that the app wires to `android.util.Log`, and JVM tests use `java.util.logging`. Never `println`, `print`, `System.out`/`System.err` or `printStackTrace`. Command-line tools under `scripts/` and `tools/` print their own result and are the exception.
- Bundled libraries must have compatible licenses (Apache-2.0 project). Never ship the GPLv3 FFmpeg extension; an own LGPL build is fine. Ship notices in the app.

## Verification and reporting

- A report is claims plus evidence: commands run with their relevant output, `file:line` references, screenshot or recording paths. Say explicitly what was not verified.
- For code changes, at minimum run `./gradlew assembleDebug` plus the relevant unit tests. Run instrumented or emulator tests when behavior on the device is affected.
- For documentation-only changes, run `git diff --check` and check that referenced paths and commands exist.
- Automated tests don't validate visual quality. For UI changes, capture emulator screenshots or recordings of the states the change affects.
- Parity ports (queue and station policies) need tests derived from the contract's examples, not hand-written guesses.

## Reviews

- Reviews are read-only. Order findings by practical severity, with file and line, concrete impact, and evidence versus inference. Separate confirmed defects, risks, and optional ideas.
- Look for duplicated product policy (accent resolution, queue rules, playback state) across screens, main-thread work, stale async results, lifecycle and process-death bugs, and credential leaks.
- Judge architecture against the app's real size. Don't recommend enterprise process (coverage targets, CI matrices, snapshot suites) without a concrete payoff.

## Scope discipline

- Do what the task card asks: no drive-by redesigns, no speculative abstractions, no experiment residue (dead variants, stale debug switches) left behind.
- Prefer targeted regression tests, small shared resolvers, and short comments that explain non-obvious product constraints.

## Docs

- Docs describe how things work now: no dates, attributions, reviewer names, "amended", "was/now" or "superseded" notes.
  When something changes, rewrite the section in place. History lives in git and `CHANGELOG.md`.
- This repo holds product docs only (README, requirements, behaviour rules, architecture/ADRs, developer
  and install guides, the changelog). Reviews, reports, task cards, plans, proposals, decision logs, research and team
  docs live outside this repository.
- A proposal is written outside this repository; when accepted, its rules go into the owning doc in the same commit as the code.
- One owner per fact, no copies between repos. The API contract is linked at its Segno tag, never copied.
- A behaviour change updates its owning doc in the same commit. Removing a feature removes its docs, scripts and config
  in the same commit. A superseded ADR or section is deleted, not bannered.
- Code comments and test names cite § numbers, REQ, BP or ADR ids, never review files, dates or people.
- A doc over about 60 KB gets trimmed or split before more is added; normative reference specs (`design/spec.md`) are
  exempt so they stay searchable in one place. Specs use a neutral voice.
- The first code review also checks the docs: history notes, dated attributions or links to private notes in product docs, and
  behaviour changes without their doc change. Before a minor release, a second reviewer checks the API spec and
  behaviour rules against the code.
