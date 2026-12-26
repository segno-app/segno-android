# Segno for Android: agent instructions

`CLAUDE.md` imports this file. If a gitignored `AGENTS.local.md` exists next to it, read it too (local machine and
test-server overrides).

## Scope, Product & Contract

- **Proportionality & scope.** Hobby Android 16 phone app (`minSdk`/`targetSdk 36`, Kotlin, Jetpack Compose, Media3,
  dark theme only, edge-to-edge, predictive back). Source of truth: `docs/requirements.md`. Build the smallest clean
  solution; no drive-by redesigns, speculative abstractions, or extra user settings beyond `docs/requirements.md`
  §3a–3b. Prefer Compose/Media3/AndroidX over custom infrastructure.
- **Non-negotiable identity:** artwork-driven accent colour from Segno, sample-exact gapless playback, artwork-first
  dark design with restrained motion, and Segno Connect semantics (ADR-017).
- **Segno owns derived data.** Accents, waveforms, ReplayGain, covers, genres, credits and Auto-DJ stations come from
  Segno; keep no fallback computation (only plain defaults: `accents.fallback` / `AccentPalette.brand`, static wavy
  waveform placeholder, no genre line).
- **Wire contract:** pinned to
  [Segno `v0.42.0` `api-v1.md`](https://github.com/segno-app/segno/blob/v0.42.0/docs/api/api-v1.md) (update both here
  and `README.md` when bumping; never link `main`). Check `GET /server` `features` before using gated features. Never
  work around API gaps silently — record the gap and ask the maintainer. Record technical decisions in `docs/adr/`.

## Android & Playback Rules

- Playback runs in a Media3 `MediaSessionService`/`MediaLibraryService`; UI communicates via `MediaController`. Never
  hold the player in a ViewModel.
- Use coroutines and `Flow`; no blocking I/O or bitmap decoding on the main thread; cancel stale artwork/colour work on
  subject change.
- Key artwork and track caches by stable IDs (`songId`/`albumId` + size/format), never credential-bearing URLs.
- **Logging:** use `android.util.Log` (app/device tests), an injected `log` callback (`core`), and `java.util.logging`
  (JVM tests). Never `println`, `System.out`/`System.err` or `printStackTrace` (except CLI tools under `scripts/` and
  `tools/`).
- **Licensing:** Apache-2.0 compatible dependencies only; never ship GPLv3 FFmpeg (own LGPL build is fine; ship notices).

## Toolchain, Devices & Git

- **Environment:** run `source scripts/lib/env.sh` first (sets `SEGNO_WORK_ROOT` and loads `segno-env.sh`). Coordinate
  devices by role via `scripts/with-lock.sh` (`docs/rules/devices.md`).
- **Device protection:** never wipe an emulator/AVD, alter adb server settings, or uninstall/clear the owner's app
  (`io.github.segno_app.android`). Test builds use `-Psegno.qaApplicationId`. Keep `tools/common/tests` guard lists
  synced with device tests.
- **Git workflow:** maintainers commit directly to `main` (**one writer at a time**, never two concurrent writers);
  outside contributors open PRs. Never commit in `$SEGNO_WORK_ROOT/segno-android-wt/`. Commit small slices citing `§`
  sections via `scripts/safe-commit.sh`. Inspect staged filenames and diff before committing; never stage someone else's
  uncommitted changes. Tags, releases and history rewrites require maintainer approval (`docs/releasing.md`).

## Privacy & Security

- Never commit credentials, non-placeholder server URLs, personal library data, real cover art, or real-library reports.
- Device tokens live only in encrypted storage or external `~/.segno-dev.properties` — never in source, fixtures, logs,
  shared screenshots or commits. Keep real-library/personal artifacts in gitignored folders (`design/_local/`, `.local/`,
  `build/`).
- Production Segno is read-only for manual checks; test builds target test/fake servers only. No build embeds a URL,
  token or credentials. Keep release keystores outside the repo. If sensitive data appears in git history, stop without
  printing it and report to the maintainer.

## Verification, Reviews & Docs

- **Verification:** run affected checks after the final edit — at minimum `./gradlew assembleDebug` + relevant unit
  tests; run emulator/device tests (`docs/rules/devices.md`) when device behaviour changes (guard gapless, cache/offline,
  Android Auto, battery, process death, Connect); capture emulator screenshots/recordings for UI changes; run
  `git diff --check` for doc-only changes. Report commands, outputs, `file:line` references, screenshots, and any
  unverified/skipped checks (**a skipped check is not a pass**).
- **Reviews:** reviews are read-only. Start with diff and requirements, inspect callers/lifecycle/tests as needed, and
  order findings by practical severity (confirmed defects vs. risks vs. optional ideas). Focus on duplicated policy,
  main-thread work, stale async results, lifecycle/process-death bugs, and credential leaks.
- **Docs:** product docs only (describe current behaviour in a neutral voice, update owning docs with code, preserve
  useful ADR rationale, link external contracts by tag, cite `§`/`REQ`/`BP`/`ADR` ids where helpful). Keep private
  process docs and reviews outside this repo.
