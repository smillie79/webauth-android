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

**Version:** 1.13.3 (versionCode 64) — consistency and recovery development branch (unreleased) · **Package:** `au.com.webauth` · **Platform:** Android 8.0+ (minSdk 26) · **Licence:** MIT

This repository is the public source for the White Rabbit WebAuth Android client. Google Play production and `webauth.com.au/source/` remain **1.13.1 (62)**; 1.13.2 and 1.13.3 are unreleased. The vault, document-authentication and portal servers remain closed source, as do the production signing key and Play credentials.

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

## 1.13.3 consistency foundation (development, not released)

- Room transactional store and `VaultRepository` for encrypted item records, deletion operations, signing/delivery states, document publication revisions and sync metadata.
- Operation payload binding (identical retry vs typed payload conflict); deletion intent-before-submit, transactional confirmation, rejection-restoration and reconciliation; separate monotonic signing and delivery states including `DELIVERY_UNKNOWN`; revision-guarded document publication.
- `AtomicFiles` atomic replacement with no copy/delete fallback; mandatory signing selfie; transport error classification for oversized success/error responses.
- **Legacy cache migration and storage authority**: deterministic account/vault scope (vault id bound to account + vault key), strict metadata results (Valid/Absent/Corrupt), transactional snapshot verification (`SNAPSHOT_VERIFIED`), changed-source `CUTOVER_PENDING`, final transactional cutover committing `ROOM_AUTHORITATIVE` last, `AwaitingInitialSync` for fresh installs, source-revision gate/retry, read-only legacy reader, and checked durable retirement (`LEGACY_RETIRED`) (P1-12, P1-28..P1-33, P2-14, P2-20..P2-22).
- **D-28..D-37 review fixes**: persistent item deletion-version records (stale sync cannot resurrect deleted items), conflict resolution requiring an authoritative server result, historical delivery-ID reuse and unaddressed callbacks rejected, Room schema v2 with exported schema and explicit 1→2 migration.
- **D-38..D-41 review fixes**: absence from a legacy snapshot never infers deletion (confirmed journal entries or authenticated legacy tombstones only; unexplained missing items are flagged for reconciliation); `MIGRATION_1_2` backfills deletion-version records and delivery attempt history with rollback-on-incomplete verification; exclusive cutover ticket freezes legacy writers, redirects them after Room authority and restores routing after restart; one decrypted-content equivalence rule for re-encrypted identical items.
- **D-22 vault path and durable signing journal**: `VaultStore` routing from durable authority (fail-closed on corrupt authority or DB failure); `VaultFragment` sync commits bookkeeping, authenticated tombstones and items in one Room transaction, with journalled deletes reconciled on the next sync using durable listing-sequence boundaries; edits recorded via `recordServerAcceptedItem`; rotation/account deletion clean up scopes with durable retries; `DocumentsActivity` records a digest-bound `PREPARED` signing before upload, reconciles unknown outcomes against the server status endpoint (never auto-resubmitted), records delivery/results transactionally and preserves user `SIGN_AGAIN` decisions separately. `ROOM_CUTOVER_ENABLED` is on by default on this development branch; production remains HOLD.
- **D-23 genuine process-death tests**: debug-only `:crashvictim` process is killed with `Process.killProcess` while holding an open Room transaction or running migration (sync commit, deletion confirmation, signing completion, legacy import, final cutover); the test reopens the database, verifies no partial commit and a successful retry. Release builds do not include the service.
- **D-23 round 5c**: real-socket interrupted-download tests (dropped fixed-length/chunked transfers, digest mismatch and non-PDF body preserve the previous file with no temp file; valid download replaces atomically); kill tests during legacy import/final cutover; manual on-device trial script `docs/QA_ROOM_CUTOVER.md`.
- **QA trial round 6**: unlock screen never shown over a live session and no stranded `Deriving key…` (`UnlockFlowPolicy`); offline live session stays open; unknown signing warning stays visible; scope/account cleanup now clears signing operations, delivery attempts and document publications (Q-6). Server blockers fixed on CT106: `webauth-docs` WAL directory ACL and a narrow ModSecurity exception for `DELETE /vault-api/v1/account`. All 14 manual trial steps pass; see `docs/QA_ROOM_CUTOVER-RESULTS.md`.
- **Round 7**: Room storage is **on by default** on this development branch (`ROOM_CUTOVER_ENABLED=true`; kill switch `-PwebauthRoomCutover=false`); signing journal is account-scoped (`signing:v1`, Q-7) so duplicate-signing protection survives key rotation and is cleared only by account deletion; listing truncation check extracted to `VaultSyncPolicy.listingIsTruncated`. Steps 11–13 re-verified on device.
- **Round 8 (D-26, D-44..D-53)**: explicit legacy tombstone metadata replaces inferred deletion (D-49); corrupt/DB-failure storage routing fails closed with a recovery screen (D-50/D-51); signing refuses without account scope and migrates old vault-scoped rows (D-52); original unknown signing outcome is preserved with separate `SIGN_AGAIN` decision metadata in Room schema v3 (D-45); signing/deletion persistence failures yield explicit pending outcomes and transactional result writes (D-46); only SIGNED counts as definitely signed and UI wording follows server evidence (D-48); cleanup failures are durably retried (D-44); legacy gate waits run off the UI thread with an upgrade state (D-53); deletion reconciliation uses durable listing sequences (D-22 decision #3); downloads are guarded by authoritative server revisions (D-26). CT106 server enforces operation IDs/idempotency and exposes a signing-status query (`GET /v1/operations/{id}`); 38 real-server checks pass.
- **Round 8 review follow-ups (2026-12-20)**: R-1/R-2 applied (fail-closed no-identity routing after retirement; publication record written before file replacement). CT106 S-1 fixed (`documents.operation_id` written atomically; a document-backed signing is never FAILED; startup/status reconcile PROCESSING to SIGNED or stale document-less to `signing_processing_expired`) and S-2 fixed (delete retry returns stored result before vault-epoch check). The transactional delivery outbox is live: durable `delivery_outbox`/`delivery_attempts`, stable Message-ID, background worker, SMTP acceptance evidence, crash-safe `DELIVERY_UNKNOWN`, provider-log reconciliation, new-ID retry after FAILED only, and client state/UI reconciliation.
- **Screen refactor — round 9 (D-42/R-3, 2026-12-20)**: `SyncScreenPolicy`, `ScreenFeedbackPolicy` and `DownloadRevisionPolicy` now hold the sync, outcome-wording and download-revision decisions formerly inside `VaultFragment` and `DocumentsActivity`; screens render only. R-3 makes document publication records account-scoped so key rotation preserves the D-26 guard. 17 new JVM policy tests plus an R-3 instrumentation regression.
- **D-42 coverage floors, API matrix and S24 E2E — round 11 (2026-12-20)**: extracted `DocumentScreenText`, `VaultAuthScreens`, `VaultLobbyScreen` and `VaultStatusScreens`; added `DocumentsScreenCoverageTest` (6), `VaultFragmentScreenCoverageTest` (11), debug `StageTestProvider`, D22 publication coverage, `AtomicFilesTest`, `TransportErrorClassifierTest` and signing-state-machine transitions. All nine D-42 component floors pass through `scripts/coverage-floors.py` (see `docs/TESTING.md`); combined coverage is 61.4% line / 49.3% branch. 168 JVM tests and 135 instrumentation tests pass on API 26, API 34 (default and kill switch) and API 36. Physical S24 E2E passed with an isolated signed release build (production Play-signed 1.13.1 left untouched because the Google Play signing key cannot be replaced locally): pairing, vault creation, Room cutover, login add/search/delete, biometric enable/unlock, passphrase unlock, PDF sign/selfie/verify/download, legal QR share create/register/revoke, and account deletion. Minified release APK launched offline on API 34 with no crash or cache residue. Server D-58 fixed `DELETE /v1/account` foreign-key failures on `vault_operations`/`browser_hints`/`push_tokens` (backup `/root/webauth-round11-backup-20261220/`; server suite 54 pass, 1 skipped).
- **Security assessment response — round 12 (2026-12-20)**: BouncyCastle 1.78.1 → 1.86 (OSV: 5 advisories on 1.78.1, 0 on 1.86; Argon2 KAT pins reference outputs; JaCoCo 0.8.16 for its Java 25 classes); Android 12+ device-transfer blocked by `data_extraction_rules.xml` and `fullBackupContent="false"`; Comsend Play app-signing certificate added to `ServiceIdentityRules` after checking the S24's Play-installed companions (CPD already matched); remaining findings documented for release-owner acceptance in `docs/SECURITY_ASSESSMENT_DISPOSITIONS.md`. Echo Chamber re-scan: findings 12 → 9 (all nine accepted items), T35 OSV dependency check passes, executor controls 11/11.
- **Round 10 review fixes (D-55/D-56/D-57, 2026-12-20)**: immutable revision-specific document publication paths with physical digest verification before idempotent trust and before forwarding; committed-reference cleanup and a genuine process-death test after file publication before DB commit (closes R-2); durable, serialized, commit-checked cleanup scheduling with explicit `SchedulingFailed` reporting; digest-derived account/document/revision filenames plus server-side UUID document-ID validation. **R-4/R-5 follow-ups (`ab5985b`)**: startup cleanup preserves every account's committed publications on the device and removes only stale or just-emptied folders, never a fresh folder reserved by an in-flight download.
- 168 JVM unit tests and 135 Android instrumentation tests; both pass with cutover default ON and `-PwebauthRoomCutover=false`, and the suite also passes on API 26 and API 36 emulators. Combined coverage 61.4% line / 49.3% branch (61.9% instruction, 62.8% method); all nine D-42 component floors pass and the policy classes are at 100% line coverage. D-15..D-21, D-24..D-27, D-28..D-37, D-38..D-41, D-22/D-23, Q-1..Q-7, D-44..D-53, R-1..R-5, S-1/S-2, D-55..D-57, D-58, D-42 coverage, the security assessment response and the delivery outbox are implemented and verified. Production release remains HOLD pending a fresh review sign-off, Play-signed upgrade smoke, web mailbox/magic-link E2E and docs-service deletion propagation.

See [CHANGELOG.md](CHANGELOG.md), [docs/CONSISTENCY_ARCHITECTURE.md](docs/CONSISTENCY_ARCHITECTURE.md), [docs/BACKEND_CONTRACTS.md](docs/BACKEND_CONTRACTS.md) and [docs/TESTING.md](docs/TESTING.md).

## Reliability update in 1.13.2

- Document and photograph I/O moved off the UI thread with bounded streaming limits (30 MB upload, 10 MB photo, 50 MB raw response, 4 MB JSON); uploads use `MultipartBody` temp files and downloads stream directly to disk.
- Confirmed vault deletions are serialised through `VaultCacheWriteGate`, update the encrypted cache immediately and reject stale writes from cancelled syncs.
- Unreadable local vault cache entries now raise `VaultCacheException` and are surfaced in the UI instead of looking like an empty vault.
- Pending signing uploads, biometric/selfie stage and QR scan state survive activity recreation; the device token is not written to saved activity state; staged temp files are scoped and cleaned up.
- Push token registration is deduplicated and tracks successful registration per device.
- 65 JVM unit tests and 9 Android instrumentation tests pass. Measured combined coverage is **12.2% line** — a low baseline, not a quality claim; see [docs/TESTING.md](docs/TESTING.md) for what is covered and the known gaps.
- `DocumentsActivity` file handling was extracted into `DocumentFileStore`; the activity remains large and further refactoring is still required.

See [CHANGELOG.md](CHANGELOG.md) for the full list and [docs/TESTING.md](docs/TESTING.md) for the testing limits.

## Security model

The client encrypts vault items locally with AES-256-GCM and a vault key wrapped by an Argon2id-derived master key. Device requests are signed with a non-exportable Android Keystore EC P-256 key. The master passphrase never leaves the phone.

The server is the enforcement point for authentication, authorisation, rate limits and ownership checks. See the public [security page](https://webauth.com.au/security.html) and [white papers](https://webauth.com.au/white-papers/) for the design, threat model, limits and assurance status.

## What this repository contains

- The native Android client: `app/src/main/`
- JVM unit tests: `app/src/test/` (143 unit tests)
- Android instrumentation tests: `app/src/androidTest/` (102 tests)
- Gradle build configuration, wrapper and ProGuard rules
- `README.md`, `CHANGELOG.md`, `SECURITY.md`, `LICENSE` and `.gitignore`
- Public brand image and screenshots under `docs/`
- [Architecture overview](docs/ARCHITECTURE.md), [consistency architecture](docs/CONSISTENCY_ARCHITECTURE.md), [backend contracts](docs/BACKEND_CONTRACTS.md), [defect register](docs/DEFECT_REGISTER.md), [threat model summary](docs/THREAT_MODEL.md), [testing and known gaps](docs/TESTING.md) and [release provenance](docs/RELEASE_PROVENANCE.md)
- GitHub Actions CI (`.github/workflows/android-unit-tests.yml`): unit tests, lint and coverage; API 34 emulator instrumentation job

## What it does not contain

Signing keystores, Play credentials, production configuration, push/Firebase configuration, user data, internal release tooling, or the separate vault, document-authentication and portal server source. The signed app on Google Play is the authoritative production build artifact.

## Build

Requirements: JDK 17, Android SDK with platform/build-tools 36, and the included Gradle wrapper.

```bash
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew jacocoTestReport
./gradlew assembleDebug
# With an Android device/emulator running:
./gradlew connectedDebugAndroidTest
```

A release build requires a signing key supplied separately by White Rabbit Australia. Do not put signing material in this repository.

## Releases and verification

- Public source release page: <https://webauth.com.au/source/>
- Published website archive (1.13.1 until the 1.13.2 rollout): `webauth-source-1.13.1.zip` (SHA-256 `eb5f5fdd72e1abe8a4b866f9d8d4361e74c5f651281eb9abcc181bbdfc25bd47`)
- Google Play carries the current production app; `main` here is 1.13.2 source prepared for rollout. The website's direct APK is the legacy 1.9.3 reference build.
- Locally prepared and signed 1.13.2 artefacts (hashes and verification steps in [docs/RELEASE_PROVENANCE.md](docs/RELEASE_PROVENANCE.md)):
  - `webauth-1.13.2.apk` — `dec53fa31bebfe1b8a7a2548de75b824d2653f67b8b9072818a5891cbae29f9b`
  - `webauth-1.13.2.aab` — `a9656880eec2e6986ad9e1b97d79e6e9194c35451628e53c8843dba2fda0e5f8`
- The Play Store signing certificate SHA-256 is `C69D59C3C382BFC0E9EBCF0C78B06872F0502CD3E20AADAB127079EC1F51321E`, matching the 1.13.2 verification build.
- GitHub releases start with the `v1.13.1` tag for the initial public source snapshot.

## Reporting security issues

Email **admin@webauth.com.au** with a clear description and reproduction steps, or see the [vulnerability disclosure policy](https://webauth.com.au/security/vdp.html) and [security.txt](https://webauth.com.au/.well-known/security.txt).

Please do not include live user secrets or production data, and do not disclose security issues in a public issue tracker.

## Licence

MIT — see [LICENSE](LICENSE). The licence covers the source code in this repository. It does not grant rights to White Rabbit Australia trademarks, branding, screenshots or the production signing key.

---

White Rabbit Australia · [webauth.com.au](https://webauth.com.au/) · [Privacy](https://webauth.com.au/webauth-privacy.html) · [Terms](https://webauth.com.au/webauth-terms.html)
