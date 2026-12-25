# Releasing

GitHub tests and builds a release, the maintainer signs it, and a person publishes it. The signing key never goes to GitHub.

1. On `main`: set `segno.versionName` and a higher `segno.versionCode` in `gradle.properties`, and give the version its
   section in `CHANGELOG.md` (`## <version>`, no date). That section becomes the text of the release page. Run the
   device tests that the changes need (`docs/rules/devices.md`).
2. Tag that commit `v<version>` and push the tag. The Release workflow runs the checks, builds the APK without a signature and
   puts it into a draft release, with R8's mapping file.
3. `scripts/sign-release v<version>`: takes the unsigned APK from the draft, checks its id, version and contents, signs it, checks
   the certificate, and puts `segno-android-<version>.apk` and its checksum into the draft in its place. It moves the mapping
   file, which makes crash reports readable, out of the draft into `<folder>/<version>/`. Name the folder once per clone:
   `git config segno.mappingArchive <folder>`, or `<ssh host>:<folder>`.
4. Install that APK over the last release on a phone or an emulator, and play something.
5. Publish the draft.

A run started by hand (Actions, Release, "Run workflow") only builds, so the workflow can be tried without a tag.

## The key

`~/.segno-release.properties` names it: `storeFile`, `storePassword`, `keyAlias`, `keyPassword`. Android installs an update only
with the same key, and a lost one cannot be replaced: keep a backup apart from the computer. A local
`./gradlew :app:assembleRelease` signs with the same file when it exists. `scripts/sign-release --dry-run <unsigned.apk>` signs
a local file.
