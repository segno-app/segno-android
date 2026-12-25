# Emulators

How the test emulators are arranged, started and set up. Device roles, locks and test rules: `docs/rules/devices.md`.
Real hostnames, addresses and AVD names live only in `~/.segno-dev.properties` (`docs/qa-server.md`); `<dev-host>` below
is the Linux machine that runs the x86_64 emulators.

## 1. Roles

| Role | Host | Serial | Image | Used for |
|---|---|---|---|---|
| primary | the Mac (arm64) | `emulator-5556` | `android-36;google_apis_playstore;arm64-v8a` | the owner's own emulator; Android Auto + DHU tests first, otherwise a normal worker |
| secondary | the Mac (arm64) | `emulator-5630` | `android-36;google_apis_playstore;arm64-v8a` | device tests, settings tests |
| tertiary | `<dev-host>` (x86_64) | `emulator-5560` | `android-36;google_apis_playstore;x86_64` | device tests, settings tests |
| quaternary | `<dev-host>` (x86_64) | `emulator-5562` | `android-36;google_apis_playstore;x86_64` | device tests |

- An agent never picks an emulator by serial: it takes a role through `scripts/with-lock.sh device:<role>` or
  `device:any-test` (`docs/rules/devices.md`). `scripts/devices-status.sh` shows each role's state and lock.
- The roles map to serials in `~/.segno-dev.properties`: `segno.emu.primary` and `segno.emu.secondary` =
  `local/<serial>`, `segno.emu.tertiary` and `segno.emu.quaternary` = `tcp:<dev-host>:5037/<serial>`.
- A system image only runs on its own CPU type: no AVD or image moves between the Mac and `<dev-host>`.
- `<dev-host>`'s emulators are reached through its adb server, which listens on the LAN (port 5037). Forwards created
  on that server listen on the LAN too.

## 2. Starting and stopping

- primary: the owner's launcher; agents restart it only with `scripts/restart-primary.sh`.
- secondary: `scripts/start-test-emulator.sh <AVD> 5630`; stop with `adb -s emulator-5630 emu kill` inside its lock.
- `<dev-host>`: `~/start-devhost-emulator.sh <AVD>` and `~/stop-devhost-emulator.sh <AVD>`, copied from
  `scripts/devhost/` into its home. The AVD name ends in its role (`<name>_Tertiary`, `<name>_Quaternary`), which
  picks the port, cores and memory. The start script brings up Xvfb on `:99` and the LAN adb server when they are not
  running, and refuses to start when the AVD folder named in the `.ini` is missing.
- `scripts/emulator-watchdog.sh` (on the Mac) restarts a missing tertiary or quaternary over SSH. It reads
  `segno.devhost.ssh` (an `~/.ssh/config` alias), `segno.devhost.startScript` (default `~/start-devhost-emulator.sh`) and
  `segno.devhost.avd.tertiary` / `segno.devhost.avd.quaternary` (defaults `Segno_Devhost_Tertiary`,
  `Segno_Devhost_Quaternary`) from `~/.segno-dev.properties`. The script is a file in the dev host's home folder
  (`~/<name>.sh`) and an AVD name has only letters, digits and `_`; any other value is refused and logged as "cannot
  restart". It is started by hand before device work.
- One running emulator per AVD. Start the two `<dev-host>` emulators one at a time.

## 3. Android Auto DHU

- **On primary:** the DHU runs on the Mac: `scripts/dhu-session.sh start|stop` inside `scripts/with-lock.sh
  device:primary`, always with the silent ini (`docs/rules/devices.md`, "Android Auto phone").
- **On a `<dev-host>` emulator:** the DHU still runs on the Mac. Forward on the dev host's adb server, then point the
  DHU at it:

  ```bash
  adb -H <dev-host> -P 5037 -s emulator-5560 forward tcp:5277 tcp:5277
  "$ANDROID_HOME/extras/google/auto/desktop-head-unit" --adb=<dev-host>:5277 --config=$HOME/dhu-keepalive/dhu-720p-silent.ini
  adb -H <dev-host> -P 5037 -s emulator-5560 forward --remove tcp:5277
  ```

- The phone needs the real Android Auto app (not the built-in stub), developer mode on and the head unit server running.
  The server does not survive a cold boot: Android Auto settings, overflow menu, "Start head unit server".

## 4. Set up from scratch

### Mac (arm64)

1. SDK (Homebrew `android-commandlinetools`, `ANDROID_HOME` set by `source scripts/lib/env.sh`):
   `sdkmanager "platform-tools" "emulator" "extras;google;auto" "system-images;android-36;google_apis_playstore;arm64-v8a"`.
2. AVDs: `avdmanager create avd -n <AVD> -d pixel_9 -k "system-images;android-36;google_apis_playstore;arm64-v8a"`, with
   `hw.gpu.enabled=yes`, `hw.gpu.mode=host`, `hw.ramSize=2G` and `disk.dataPartition.size=16G` in `config.ini` (the size
   counts only when the AVD is created).
3. Launch flags (`scripts/start-test-emulator.sh` and `scripts/restart-primary.sh` use them):

   | Flag | Why |
   |---|---|
   | `-gpu host` | GPU rendering. Without a window the emulator falls back to SwiftShader software rendering, which pins the CPU, so Mac emulators always run windowed (never `-no-window`). |
   | `-feature -Vulkan` | Vulkan costs CPU for nothing the tests use. |
   | `-cores 2 -memory 2048` | Two emulators fit next to Gradle and the IDE. |
   | `-no-boot-anim -no-audio` | Faster boot; tests never play audio out loud. |
   | `-no-snapshot` | Cold boot every time: no stale snapshot state, no snapshot writes. |
   | `-partition-size 16384` | 16 GB data partition for the test library and downloads. |

4. Android Auto on primary: sign in to a Google account in the emulator's Play Store and update Android Auto; then
   Android Auto settings, tap "Version" ten times for developer mode, overflow menu, "Start head unit server".
5. Role config: the `segno.emu.*` keys in section 1.

### `<dev-host>` (x86_64, Linux)

1. Packages: `xvfb`, `x11-xkb-utils`, `mesa-vulkan-drivers`, and the user in group `kvm`.
2. SDK in `~/android-sdk`: `sdkmanager "platform-tools" "emulator" "system-images;android-36;google_apis_playstore;x86_64"`.
3. AVDs `<name>_Tertiary` and `<name>_Quaternary` from that image; their `.ini` in `~/.android/avd` may point (`path=`)
   to AVD folders on another local disk.
4. Copy `scripts/devhost/*.sh` into the home folder and set the `segno.devhost.*` keys on the Mac (section 2). With an
   Intel GPU the start script routes OpenGL over Vulkan (zink); `SWIFTSHADER=1` uses software rendering instead.
