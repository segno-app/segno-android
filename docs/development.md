# Development notes

## Signing in

The app signs in to one Segno server with a user name and password on its sign-in screen (`design/spec.md` §12). No
server address or token is built into any APK.

- **What is stored:** the server URL, user name, Segno's device id and the session token from
  `POST /api/v1/auth/login` (`api-v1.md` §3.1), Keystore-encrypted (`CredentialStore`). The password is never
  stored. The login sends a device id per install and account (`DeviceIdentity`, BP-AUTH-08): the first account
  signed in gets the install's id, every other account its own, and the same account signs in again with its own id
  (the address compared without scheme, letter case, default port or trailing slash; the user name exact). The app
  keeps the device id Segno answers; the `Segno-Device` header carries the separate `installId` (`DeviceClientName`).
- **Phone of another account:** a `400 invalid_request` on `device.id` (an id Segno has under another account) says
  so on the sign-in screen and names the Devices page, where the old entry is removed.
- **Refused token:** a `401` for the stored token (password changed, device removed under Manage → Devices) opens the
  re-login sheet over the current screen; playback stops until the user signs in again.
- **Too many failed sign-ins:** Segno answers `429 rate_limited` with `Retry-After`; the sign-in screen and the sheet
  say how long to wait. Device tests on QA-Segno share one address, so a test never repeats a wrong password.
- **Debug and release builds** have no server preset: a debug build signs in to the test server by hand, a release
  build to the user's own Segno.
- **Device tests** sign in through code with `SessionRepository.login` (fake servers: synthetic users; QA-Segno: the
  login from `~/.segno-dev.properties`, passed as instrumentation arguments, `docs/adr/015-segno-playback-and-media.md`
  §10). Scripts that need a long-lived token create one with Segno's token command; tokens never go into the repo.
