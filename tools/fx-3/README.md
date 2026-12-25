# FX-3 platform checks

Run from the repository root after `source scripts/lib/env.sh`. Every Gradle invocation uses
`--no-daemon`; run one at a time. The device runner has a 540-second wall-clock alarm plus at most 40 seconds of bounded cleanup,
uses the device role in `SEGNO_DEVICE_TARGET` (default `primary`), grants notifications, needs the default font scale,
presses Home, and force-stops and uninstalls its task packages, even on failure.

```sh
./gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleBenchmark :benchmark:assembleBenchmark :app:testDebugUnitTest :core:test -Psegno.qaApplicationId=io.github.segno_app.android.fx3 -Psegno.qaLabel="Segno test FX-3"
python3 tools/fx-3/device-check.py player
python3 tools/fx-3/device-check.py before
python3 tools/fx-3/device-check.py profile
cp build/qa/fx-3/profile/benchmark/PlatformProfile_generate-baseline-prof.txt app/src/main/baseline-prof.txt
./gradlew --no-daemon :app:assembleBenchmark -Psegno.qaApplicationId=io.github.segno_app.android.fx3 -Psegno.qaLabel="Segno test FX-3"
python3 tools/fx-3/device-check.py after
```

`before` uses CompilationMode.None; `after` requires installation of the packaged
baseline profile (CompilationMode.Partial). For a source-before comparison, build
that source revision with this same harness before collecting `before`. Both runs
perform five cold launches and eight alternating vertical Home swipes per launch.
The fixture serves 2,000 generated albums, but Home fetches its existing 24-item
shelves: this does **not** measure a 2,000-cell Albums grid. TTID is initial display,
not cached Home time-to-content. Frame metrics include launch/loading and scrolling.
No screen recording runs during timing. Perfetto traces and JSON live under
`build/qa/fx-3/<phase>/benchmark/`. Profile collection runs in a separate process
from the synthetic loopback server; release builds never gain the loopback exception.

## Notices

```sh
./gradlew --no-daemon --no-configuration-cache :app:licenceInventory
python3 tools/fx-3/generate-notices.py
python3 tools/fx-3/generate-notices.py --check
```

The committed asset lists all resolved **release runtime** artifacts, excludes
project code and test/compile-only dependencies, includes archive NOTICE/LICENSE
files, and adds the full Apache-2.0 and applicable third-party licence texts.
Review licence families when dependencies change; the script rejects new groups.
Supplemental texts come from:

- [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0.txt).
- [Mozilla Public License 2.0](https://www.mozilla.org/en-US/MPL/2.0/): OkHttp's
  embedded NOTICE identifies the compiled Public Suffix List and links its source.
- [Kotlin third-party inventory](https://github.com/JetBrains/kotlin/blob/master/license/README.md):
  the JVM stdlib's collections (GWT), unsigned helpers (Guava), time (ThreeTen BSD),
  and math (Boost). The unmodified texts are in `licences/`; these are licence
  notices, not downloaded executable code.
- Google Sans Flex's existing `app/src/main/assets/licenses/GoogleSansFlex-OFL.txt`.
