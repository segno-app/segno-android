# Segno for Android

The Android app for [Segno](https://github.com/segno-app/segno), a self-hosted music server. It plays the albums, playlists and
DJs from your own server without gaps, takes its colours from the cover, keeps music on the phone for the way, and shares one
live queue with every other device that is signed in: what plays on one can be paused, skipped or taken over from any other.

<p>
<img src="docs/images/album.webp" width="30%" alt="An album page in the colours of its cover">
<img src="docs/images/now-playing.webp" width="30%" alt="The player">
<img src="docs/images/queue.webp" width="30%" alt="The queue">
</p>

It works with Android Auto, headphones and the lock screen. There is no account to create, no tracking and no
advertising: the app talks only to your server.

## Install

You need

- a phone with **Android 16** or newer and a 64-bit ARM processor, as nearly all have;
- a server with [Segno](https://github.com/segno-app/segno#install) 0.42.0 or newer, and an account on it.

Then, on the phone:

1. Open the [latest release](https://github.com/segno-app/segno-android/releases/latest) and download `segno-android-<version>.apk`.
2. Open the file. Android asks once whether your browser may install apps: allow it, and go back.
3. Open Segno and enter your server's address, your user name and your password.

For an update, install the newer APK the same way. Your sign-in and the music on the phone stay. The app does not look
for updates itself; on GitHub, **Watch > Custom > Releases** tells you about them.

How to reach your server away from home, and what the app stores: [SECURITY.md](SECURITY.md).

## Build

You need JDK 17 and the Android SDK (`ANDROID_HOME`, or `sdk.dir` in `local.properties`). Gradle fetches the rest.

```bash
git clone https://github.com/segno-app/segno-android.git
cd segno-android
./gradlew assembleDebug
./gradlew :app:testDebugUnitTest :core:test :store:jvmTest
python3 -I -m unittest discover -s tools/common/tests
```

The APK is then `app/build/outputs/apk/debug/app-debug.apk`. It has its own signature, so Android does not install it
over a released Segno; `-Psegno.qaApplicationId=io.github.segno_app.android.dev -Psegno.qaLabel="Segno dev"` gives it an id and a name of
its own, to live beside it. The unit tests need no phone, emulator or server.

## Documents

- `AGENTS.md`: the rules for everyone who works on the app, people and agents.
- `docs/requirements.md`: what the app does and does not do; `design/spec.md` and `docs/design-language.md`: how it looks.
- `docs/adr/`: architecture decisions. `docs/development.md`: signing in and what is stored.
- `docs/releasing.md`: how a release is made. `CHANGELOG.md`: what each one changed.
- `docs/rules/devices.md`, `docs/emulators.md`, `docs/qa-server.md`: the maintainer's emulators and test server. You need them
  only for the device tests.

The app is built against Segno v0.42.0: its
[`api-v1.md`](https://github.com/segno-app/segno/blob/v0.42.0/docs/api/api-v1.md) is what app and server agree on.

## Licence

[Apache License 2.0](LICENSE). The app shows the licences of the libraries in it under Settings, About.
