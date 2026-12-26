# Security

## How to use Segno for Android safely

- **Away from home, reach your server over a VPN** (WireGuard, Tailscale and the like) **or over HTTPS.** Segno's
  [security page](https://github.com/segno-app/segno/blob/v0.42.0/SECURITY.md) explains both.
- **An `http://` address has no encryption.** The app allows it, because many home servers have nothing else, and asks before
  it sends your password. Everyone on the same network could read the password, the sign-in and what you play, also when the app
  asks for your server from someone else's Wi-Fi later.
- **Install the app only from this repository's releases.** Android updates it only with an APK that has the same signature:
  the certificate's SHA-256 is `8c9298b68b8533a79e5fd30a2d6ea8c1600827ab6b6ce8232929c69b04513109`.

## What the app does

- It talks only to the server you enter. No usage data, no ads, no other service.
- Your password is never stored. What the server gives the app instead is encrypted with a key in the Android Keystore, and
  left out of backups and of the transfer to a new phone.
- Kept music, covers and the library index are in the app's private storage, not encrypted by the app itself.
- Signing out ends the sign-in on the server and keeps the music on the phone, so that the same account need not load it
  again. Signing in with another account deletes it, and so does uninstalling the app.
- It trusts certificates that you installed on the phone yourself, so that a home server with its own certificate works.
- The car, the lock screen, headphones and apps with access to your notifications can see what plays and control it.
- Only if you turn it on in Settings, it switches Tailscale on and off.

## Supported versions

Only the newest version gets fixes.

## Reporting a problem

Please do not open a public issue for a security problem. Use **Report a vulnerability** on the repository's Security tab,
which only the maintainer can read. Say which version you run, what happens and how to repeat it. Leave out your server's address,
passwords and tokens.

Segno is a hobby project with a single maintainer. Reports are read and fixed on a best-effort basis: there is no promised
response time and no bug bounty.
