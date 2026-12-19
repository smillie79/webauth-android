# Release provenance and verification

## Current source version

- Version: **1.13.2** (`versionCode` 63)
- Package: `au.com.webauth`
- Minimum Android: 8.0 (API 26); target SDK 36
- Play production at preparation time: **1.13.1 (62)** — the 1.13.2 Play rollout is pending
- Licence: MIT (see [LICENSE](../LICENSE))

The source for 1.13.2 is the reliability update recorded in [CHANGELOG.md](../CHANGELOG.md). The locally prepared artefacts below were rebuilt after the cache/token/streaming hardening changes on `main`; test coverage and known gaps are recorded in [TESTING.md](TESTING.md).

- Initial 1.13.2 reliability commit: `073f229c154b75a051617d5b5067cdbc7929ebbf`
- Follow-up CI/README commit: `57023bbcb9521d7bf29090daaac3ce4979ff452a` (no application source change)
- Reliability-hardening changes on `main` after `9839080` are the build source for the rebuilt artefacts below (device-token saved-state fix, cache write gate, streaming uploads/downloads, cache exception surfacing, instrumentation tests)
- Initial 1.13.1 release tag: `v1.13.1` at `0967dd257df4cae4907362fd55eb12f1c434e292` (GitHub Release published)

## Signing identity

The release APK and AAB are signed with the White Rabbit WebAuth release key. The signing certificate SHA-256 is:

`C69D59C3C382BFC0E9EBCF0C78B06872F0502CD3E20AADAB127079EC1F51321E`

This matches the certificate used for the 1.13.1 Play release. The signing keystore and password are never stored in this repository.

## Locally prepared 1.13.2 artefacts (2026-12-19)

These were built and signed from the 1.13.2 source with the release key, then verified with `apksigner`:

| Artefact | SHA-256 |
|---|---|
| `webauth-1.13.2.apk` | `dec53fa31bebfe1b8a7a2548de75b824d2653f67b8b9072818a5891cbae29f9b` |
| `webauth-1.13.2.aab` | `a9656880eec2e6986ad9e1b97d79e6e9194c35451628e53c8843dba2fda0e5f8` |

The previously published 1.13.1 source archive remains at <https://webauth.com.au/download/webauth-source-1.13.1.zip> (SHA-256 `eb5f5fdd72e1abe8a4b866f9d8d4361e74c5f651281eb9abcc181bbdfc25bd47`) until the 1.13.2 site release is published.

## Build commands

Requirements: JDK 17 or newer, Android SDK platform 36 and build-tools 36.0.0, and the included Gradle wrapper (Gradle 8.11.1). The verification build used OpenJDK 21.0.13 with Java 17 bytecode targets.

```bash
./gradlew testDebugUnitTest --offline
./gradlew assembleDebug --offline
```

Signed release build (provide signing material only through environment variables; never commit it):

```bash
WEBAUTH_KEYSTORE=/path/to/webauth.keystore \
WEBAUTH_KS_ALIAS=webauth \
WEBAUTH_KS_PASS="$(cat /path/to/keystore-password)" \
./gradlew assembleRelease bundleRelease
```

Outputs:

- `app/build/outputs/apk/release/app-release.apk`
- `app/build/outputs/bundle/release/app-release.aab`

## Verification steps for a user

1. Check the source version in `app/build.gradle`: `versionName "1.13.2"`, `versionCode 63`.
2. Confirm the signing certificate SHA-256 in the distributed APK/AAB matches the fingerprint above:
   ```bash
   apksigner verify --print-certs webauth-1.13.2.apk
   ```
3. Compare the artefact's SHA-256 with the value published alongside the release.
4. The official signed build is the artefact distributed on Google Play / <https://webauth.com.au/>. Source is published at <https://webauth.com.au/source/> and this repository.

## Reproducibility note

Android Gradle builds are not guaranteed to be bit-for-bit reproducible across different JDK, Android SDK or build-tool versions. Treat matching signing-certificate fingerprints, version code, source commit and published checksums as the practical provenance checks. Full reproducible-build support is not claimed.


## 1.13.3 development branch note

The `release/1.13.3` branch contains in-progress 1.13.3 (versionCode 64) work against the frozen consistency architecture. No 1.13.3 artefact is released or published; 1.13.2 build 63 remains unreleased and no new build should reuse build 63. Final 1.13.3 provenance will record the exact tagged commit, schema/migration version, backend contract version and artefact hashes after all release gates pass.
