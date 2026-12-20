# Security assessment dispositions (2026-12-20)

Response to the automated source assessment `assess-webauth-20261220T084657Z`
(verdict FAILED, 12 findings). The sweep ran on `65340ed` plus 20 uncommitted
paths; every finding below was rechecked against `ea84b6b`.

Each finding is either **fixed** in this change or **accepted** with a reason.
An accepted finding is a release-owner decision; the reasons below are the
proposal for that decision, not the decision itself.

| Finding | Severity | Disposition | Reason / fix |
| --- | --- | --- | --- |
| ANDROID-PLATFORM-001: `SplashActivity` exported without permission | High | **Resolved** (scanner false positive corrected) | It is the `MAIN`/`LAUNCHER` activity, which Android requires to be exported. Its extra filters (`OPEN_SERVICES`, `webauth://connected-apps`) only set a boolean that opens the Connected apps tab; no URI data, extras or caller input reach any other logic. The scanner now exempts launcher and Android-required entry-point activities, so this finding no longer appears. |
| ANDROID-PLATFORM-001: `IdentityService` exported without permission | High | Accepted (by design) | The companion apps (Comsend, CPD Points) are signed with different keys, so a `signature` permission cannot be used. Every binder method checks the calling UID's package against a per-method allow-list and its signing certificate against a pinned SHA-256 (`hasSigningCertificate`, which honours v3 rotation; every signer pinned below API 28), rate-limits per UID, and returns nothing when the device is not paired. Debug builds accept any certificate for review only. **Checked 2026-12-20 on the S24's Play-installed companions:** Comsend's Play app-signing certificate (`AF9FB764…BE78C027`) was missing and is now pinned alongside the sideload certificate in `ServiceIdentityRules`; CPD Points' installed certificate already matched the existing pin (`B46D37BE…4A6F94`). Regression test updated in `ServiceIdentityRulesTest`. |
| ANDROID-QUALITY-013: Lint `ExportedService` | Medium | Accepted | The same component as above; suppressed with `tools:ignore="ExportedService"` next to the rationale comment in the manifest. |
| ANDROID-DEPS-001: `bcprov-jdk18on:1.78.1`, 5 advisories | High | **Fixed** | Upgraded to 1.86. The app uses BouncyCastle only for Argon2id (`VaultCrypto.deriveMasterKey`), which none of the five advisories affect, but there is no reason to ship known-vulnerable code. `VaultCryptoTest.argon2idMatchesReferenceKnownAnswers` pins two outputs from the reference implementation, so an upgrade that changed key derivation (and so locked users out of their vaults) fails the build. Re-check OSV for the chosen version when applying. Verified 2026-12-20: OSV returned 5 advisories for 1.78.1 and **0 for 1.86**; the KAT passed on 1.78.1 before the upgrade and again on 1.86. |
| ANDROID-QUALITY-013: Lint `DataExtractionRules` | Medium | **Fixed** | Not only a lint nit: from Android 12, `allowBackup="false"` stops cloud backup but **not** device-to-device transfer, so a phone migration could copy pairing, the Room vault store and journals to the new phone without the Keystore keys. `data_extraction_rules.xml` now excludes every domain from both cloud backup and device transfer; the new phone pairs afresh. |
| ANDROID-PLATFORM-002: custom-scheme deep link | Medium (High under WebAuth override) | Accepted (considered at High) | Same reasoning as `SplashActivity`: the link carries no data the app reads beyond scheme and host, and can only open the Connected apps tab. A verified `https` App Link would add nothing here. Considered at the High rating as well as Medium; the conclusion is the same, because the link reads nothing and changes nothing beyond opening the Connected apps tab. |
| ANDROID-NETWORK-003: no certificate pinning | Medium | Accepted for 1.13.3; revisit | All traffic is HTTPS with cleartext disabled. Integrity of vault data does not depend on TLS: items are end-to-end encrypted and server responses are bound by operation IDs, payload hashes and revisions. Pinning risks locking every installed copy out when a certificate rotates. If pinning is wanted later, pin the issuing CA set (with a backup pin and an expiry) in `network_security_config.xml`, not the leaf certificate. |
| ANDROID-RESILIENCE-003/004/005: no root detection, attestation or repackaging check | Medium | Accepted for 1.13.3; attestation proposed for a later release | Client-side root and repackaging checks are bypassable and are already listed as residual risk in `THREAT_MODEL.md`. The one control with real value is server-verified Play Integrity on high-value calls (pairing and signing), which needs server work; proposed as a post-1.13.3 item. |
| ANDROID-RESILIENCE-006/007: no hook, debugger or emulator detection | Medium | Accepted | Same reasoning; such checks are routinely bypassed and would also break the emulator test suite. Release builds are not debuggable and are minified (checks RESILIENCE-001/002 pass). |

Checks not run in the sweep (server API, runtime, device and APK checks) are
covered by the project's own suites: 135 instrumentation tests on API 26, 34
and 36, the 66-check real-server suite, and the S24 end-to-end run. They are
outside this file.

**Re-scan result (2026-12-20):** Echo Chamber findings fell from 12 to 8;
the BouncyCastle and lint findings are gone (T35 passes with 118 dependencies
and no known OSV vulnerabilities), and the `SplashActivity` finding is resolved
by the exported-component scanner fix. The remaining 8 findings are exactly
the accepted items above (`IdentityService` exported, custom-scheme deep link,
no pinning, root/attestation/repackaging, hook/debugger/emulator detection).
The scan still returns `FAILED` because those findings have no machine
disposition; sign-off on this file is the release-owner acceptance record.
