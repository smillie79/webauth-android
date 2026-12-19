<p align="center">
  <img src="docs/images/webauth-logo.png" width="128" height="128" alt="White Rabbit WebAuth shield">
</p>

<h1 align="center">WebAuth for Android</h1>

<p align="center">
  Native encrypted password vault, paired devices, document authentication and passkey access for White Rabbit WebAuth.
</p>

<p align="center">
  <a href="https://webauth.com.au/app/">Get the app</a> ·
  <a href="https://webauth.com.au/source/">Source release</a> ·
  <a href="https://webauth.com.au/security.html">Security &amp; assurance</a> ·
  <a href="https://webauth.com.au/">Website</a>
</p>

---

**Version:** 1.13.1 (versionCode 62) · **Package:** `au.com.webauth` · **Platform:** Android 8.0+ (minSdk 26) · **Licence:** MIT

This repository is the public source for the White Rabbit WebAuth Android client. The current production app is on [Google Play](https://play.google.com/store/apps/details?id=au.com.webauth). The vault, document-authentication and portal servers remain closed source, as do the production signing key and Play credentials.

## Screenshots

<p align="center">
  <img src="docs/screenshots/vault.png" width="210" alt="Encrypted password vault with demo entries">
  <img src="docs/screenshots/add-login.png" width="210" alt="Add login form">
  <img src="docs/screenshots/devices.png" width="210" alt="Paired devices and linking">
</p>

<p align="center"><em>Illustrative screens from the public app page. All entries are demo data.</em></p>

## What the client does

- **Native encrypted password vault** — AES-256-GCM vault items, an Argon2id-derived key wrap, biometric unlock and vault-key-only offline cache controls.
- **Five-tab app shell** — Home, Vault, Devices, Services and More.
- **Device management** — per-device 8-character linking codes and browser sign-in approval.
- **Documents** — document authentication, secure document actions and QR shares (Privileged legal and Anonymous registers).
- **Operations and recovery** — service status checks, recovery kit and security settings.

## Security model

The client encrypts vault items locally with AES-256-GCM and a vault key wrapped by an Argon2id-derived master key. Device requests are signed with a non-exportable Android Keystore EC P-256 key. The master passphrase never leaves the phone.

The server is the enforcement point for authentication, authorisation, rate limits and ownership checks. See the public [security page](https://webauth.com.au/security.html) and [white papers](https://webauth.com.au/white-papers/) for the design, threat model, limits and assurance status.

## What this repository contains

- The native Android client: `app/src/main/`
- JVM unit tests: `app/src/test/`
- Gradle build configuration, wrapper and ProGuard rules
- `README.md`, `SECURITY.md`, `LICENSE` and `.gitignore`
- Public brand image and screenshots under `docs/`

## What it does not contain

Signing keystores, Play credentials, production configuration, push/Firebase configuration, user data, internal release tooling, or the separate vault, document-authentication and portal server source. The signed app on Google Play is the authoritative production build artifact.

## Build

Requirements: JDK 17, Android SDK with platform/build-tools 36, and the included Gradle wrapper.

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

A release build requires a signing key supplied separately by White Rabbit Australia. Do not put signing material in this repository.

## Releases and verification

- Public source release page: <https://webauth.com.au/source/>
- Current release archive: `webauth-source-1.13.1.zip` (SHA-256 `eb5f5fdd72e1abe8a4b866f9d8d4361e74c5f651281eb9abcc181bbdfc25bd47`)
- The website's direct APK is the legacy 1.9.3 reference build. Google Play carries the current production app (1.13.1, versionCode 62).
- The Play Store signing certificate SHA-256 is `C69D59C3C382BFC0E9EBCF0C78B06872F0502CD3E20AADAB127079EC1F51321E`.

## Reporting security issues

Email **admin@webauth.com.au** with a clear description and reproduction steps, or see the [vulnerability disclosure policy](https://webauth.com.au/security/vdp.html) and [security.txt](https://webauth.com.au/.well-known/security.txt).

Please do not include live user secrets or production data, and do not disclose security issues in a public issue tracker.

## Licence

MIT — see [LICENSE](LICENSE). The licence covers the source code in this repository. It does not grant rights to White Rabbit Australia trademarks, branding, screenshots or the production signing key.

---

White Rabbit Australia · [webauth.com.au](https://webauth.com.au/) · [Privacy](https://webauth.com.au/webauth-privacy.html) · [Terms](https://webauth.com.au/webauth-terms.html)
