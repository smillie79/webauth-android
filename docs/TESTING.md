# Testing and known gaps

This page records what is tested, how it is run, and what is still missing. It is intentionally conservative: a green build is not evidence of production readiness or security assurance.

## How tests run

| Layer | Command | Location |
|---|---|---|
| JVM unit tests | `./gradlew testDebugUnitTest` | `app/src/test/` |
| Android lint | `./gradlew lintDebug` | Android lint report |
| Coverage report | `./gradlew jacocoTestReport` | `app/build/reports/jacoco/jacocoTestReport/` |
| Coverage floors | `python3 scripts/coverage-floors.py app/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml` | `scripts/coverage-floors.py` |
| Instrumentation tests | `./gradlew connectedDebugAndroidTest` (requires a device/emulator) | `app/src/androidTest/` |
| Debug build | `./gradlew assembleDebug` | `app/build/outputs/apk/debug/` |

CI runs unit tests, lint, unit coverage and a debug build, plus a second job on an Android 14 (API 34) emulator that runs instrumentation tests and produces a combined coverage report.

## Current baseline (2026-12-20)

- **168 JVM unit tests** pass (0 failed, 0 skipped), including `ScreenPolicyTest` (17), D-57 `DocumentFileStoreTest`, D-42 policy tests, `AtomicFilesTest`, `TransportErrorClassifierTest`, `ConsistencyModelsTest` and the BouncyCastle 1.86 Argon2 known-answer test (`VaultCryptoTest.argon2idMatchesReferenceKnownAnswers`, also verified to pass on 1.78.1 before the upgrade).
- **135 Android instrumentation tests** pass:
  - Android 14 (**API 34**) emulator: default cutover-on build and `-PwebauthRoomCutover=false` kill-switch build.
  - Android 16 (**API 36**) emulator: default cutover-on build.
  - Android 8.0 (**API 26**) emulator: default cutover-on build and `-PwebauthRoomCutover=false` kill-switch build.
  - Re-run after the security assessment fixes (BouncyCastle 1.86, data-extraction rules, companion Play certificate pin): all five configurations pass.
  - New in the D-42 pass: `DocumentsScreenCoverageTest` (6), `VaultFragmentScreenCoverageTest` (11, covering pairing/create/unlock/loading/error/storage recovery, account routes, create success/failure, NFC-fallback unlock and epoch refusal, sync/filter/offline/integrity/delete, tombstone authentication, rollback/unverified fallback, v1 format migration, legacy delete, 409 relock, item menu and biometric helper paths), `DocumentFileStoreInstrumentedTest` additions with the debug `StageTestProvider`, and `D22RoomPathInstrumentedTest` publication-query/clear coverage.
- **Measured combined coverage (JaCoCo, unit + instrumentation):** **61.4% line / 49.3% branch / 61.9% instruction / 62.8% method / 66.5% class**. JaCoCo is pinned to 0.8.16 for AGP instrumentation and Gradle tests because BouncyCastle 1.86 ships Java 25 multi-release classes (class-file major 69; 0.8.14+ required).
- **D-42 component coverage floors all pass** (`scripts/coverage-floors.py`, line coverage):

| Component | Coverage | Floor |
|---|---|---:|
| `VaultRepository` | 90.8% (476/524) | 90% |
| Deletion journal / operation store | 98.7% (659/668) | 95% |
| Atomic file replacement (`AtomicFiles`, `DocumentFileStore`) | 100.0% (160/160) | 95% |
| Signing operation coordinator | 97.8% (446/456) | 90% |
| Error classification | 100.0% (26/26) | 95% |
| Synchronisation controller | 94.3% (133/141) | 90% |
| `DocumentsActivity` (+ extracted `DocumentScreenText`) | 79.7% (739/927) | 60% |
| `VaultFragment` (+ extracted auth/lobby/status screens) | 87.0% (531/610) | 70% |
| Application aggregate | 61.3% (8512/13896) | 35% |

- **Screen split (D-42):** pure wording/formatting moved to `DocumentScreenText`; view construction moved to `VaultAuthScreens`, `VaultLobbyScreen` and `VaultStatusScreens`; `VaultFragment` keeps state/orchestration and `DocumentsActivity` keeps activity lifecycle, dialogs and API/storage calls. No behaviour change intended; all instrumentation tests pass after the split.
- **Security assessment response (2026-12-20):** `docs/SECURITY_ASSESSMENT_DISPOSITIONS.md` records dispositions for the 12-finding source sweep. Fixed: BouncyCastle 1.78.1 → 1.86 (OSV: 5 advisories for 1.78.1, 0 for 1.86; Argon2 KAT pins reference outputs) and Android 12+ device-transfer exclusion via `data_extraction_rules.xml` plus `fullBackupContent="false"` (`allowBackup="false"` alone did not block phone-to-phone transfer); `ExportedService` lint suppressed with rationale. Also verified the S24's Play-installed Comsend certificate and added it alongside the sideload certificate in `ServiceIdentityRules` (CPD's installed certificate already matched). Re-scan with Echo Chamber: findings fell from 12 to 9; the remaining 9 are the accepted items in the dispositions document (exported launcher/identity components, custom-scheme deep link, no pinning/root/attestation/hook/emulator detection). T35 dependency check passes: 118 dependencies, no known OSV vulnerabilities.
- **Review real-server checks:** **28 review checks** pass on CT106 using temporary docs instances and a loopback STARTTLS SMTP sink (script `/root/webauth_round8_review_real_tests.py`, log alongside), including rejection of malformed server document identifiers. The **38 round-8 regression checks** passed before the old live-email script was guarded against accidental reruns. The review suite sends **no live email**, so it creates no mail-gateway bounce notices in `ian@` or `admin@webauth.com.au`.
- **Vault server tests:** **55 tests run, 54 pass, 1 skipped** via `./venv/bin/python -m unittest discover -s tests` on CT106, including the new `AccountDeletionForeignKeyTest` and a corrected pre-existing tombstone test call. The account-deletion fix is detailed under D-58 in `docs/DEFECT_REGISTER.md`.
- **Physical S24 (SM-S928B, Android 17 / API 37) end-to-end run:** passed with an isolated signed release build `au.com.webauth.e2e` (same source/certificate, `applicationIdSuffix ".e2e"`) because the S24's installed Play build is signed with the Google Play App Signing certificate (`b4f4dcf9…`), which a local upload-key signed APK (`c69d59c3…`) cannot replace in place; uninstalling would erase the production app's vault pairing data (`allowBackup=false`). The installed production app remains **1.13.1 (62)** and untouched. Verified on the S24: pair with a one-time admin code, create a new vault, Room cutover, add/search/delete a login, biometric enable (fingerprint prompt), biometric unlock, passphrase unlock after relaunch, upload/sign a PDF with selfie capture, verify PAdES valid/hash unchanged/photo captured, download the signed PDF, create/view/revoke a privileged legal QR share, delete the QA vault account and return to the Pair screen. The QA account had no real mailbox, so the post-signing email delivery correctly reported failure; the app kept the signed document and reported the delivery failure. After the run, the QA test document/share/operation rows were removed from `webauth-docs` and the QA account from `webauth-vault`; backups are in `/root/webauth-round11-backup-20261220/`. The public verify page returned HTTP 200 in headless Chromium (`Registered document — Certificate Verification`); full web magic-link sign-in was not exercised because the QA account has no mailbox.
- **Minified release smoke:** signed release APK (R8 minified) installed and launched on the API 34 emulator in airplane mode; Home and Vault (Pair) screens rendered, More → About showed `Version 1.13.3 (64)`, no crash in logcat, and the release cache contained only the ART oat cache with no temp/signed-document residue. Startup offline on a paired device with a live session is also covered by `VaultFragmentScreenCoverageTest` and the QA trial.
- **Cutover default:** `ROOM_CUTOVER_ENABLED` is `true` by default; both test suites pass with default and `-PwebauthRoomCutover=false`.
- **Lint:** `lintDebug` passes with warnings remaining (pre-existing warnings are not yet cleaned up or baselined).
- **Signing verification:** release APK/AAB signing certificate matches the White Rabbit release upload key (`C69D59C3…51321E`). Production S24 Play install uses the Google Play App Signing key, not this upload key.
- **Server account deletion (D-58):** the S24 E2E run exposed a 500 on `DELETE /v1/account` when the account had `vault_operations` (e.g. after signing/deleting items). Fixed on CT106 before deleting the QA account; server tests cover `vault_operations`, `browser_hints`, `push_tokens` and `device_link_codes` hint cleanup. Remaining server follow-up: `webauth-vault` account deletion does not currently propagate to `webauth-docs` records/blobs owned by that email; QA residue was removed manually for this run.

## What the tests cover now

- Bounded stream/file reads and oversize rejection.
- Multipart body construction, SHA-256 matching, header sanitisation and temp-file cleanup on failure.
- Cache-write revision gate, stale-writer rejection and delete-writer ordering.
- Vault cache round-trip, corrupt-cache exception instead of empty list, wrong-key rejection (instrumentation, AndroidKeyStore).
- Private file staging, delete scoping, stale cleanup, account-isolated immutable publication paths and fresh-folder retention (instrumentation).
- Document file name sanitisation, digest-derived components, traversal rejection and provider metadata/oversize/missing-stream handling.
- `DocumentsActivity` recreation, pending upload state restoration, absence of the device token from saved activity state, document list/identity/delivery/empty/share-register/incoming-share/local-server refresh/events/download publication/stale-revision rejection/prepareUpload/comparePhoto/uploadAndSign flows (instrumentation).
- Vault screen states and flows through pairing/create/unlock/loading/error/storage recovery, account routes, sync/tombstone/rollback/v1 migration/offline/integrity/delete/feedback and biometric helper paths (instrumentation).
- Push token registration deduplication and vault deletion cache policy.
- 1.13.3 foundation: canonical operation payload binding, deletion state machine and Room transactions (intent/confirm/reject/reconcile/quarantine), separate monotonic signing/delivery states including DELIVERY_UNKNOWN, document revision publication guard, AtomicFiles interrupted/concurrent replacement and clock-jump cleanup, mandatory signing selfie policy, transport error classification for oversized success/error responses.
- D-15..D-21 implementation-review fixes: download content validation before atomic move (non-empty/Content-Length/digest/PDF structure), version-aware deletion confirmation, transactional `completeSigning` result persistence, delivery gated on SIGNED, authoritative cancellation rules, single-transaction offline snapshot with unknown-state fail-closed recovery, cancellation propagation.
- File-backed Room recovery suite (`VaultRepositoryFilePersistenceTest`): persist deletion/signing/delivery/publication operations, close DB, reopen from disk and recover outstanding operations.
- D-24..D-27 fixes: generic deletion setter restricted to intermediate states; version-aware rejection restoration and general upsert; PdfRenderer structural validation in managed downloads; immutable delivery/provider IDs and delivery_attempts history/retry; duplicate handler/double-confirmation cleanup.
- Legacy cache → Room migration and authority model: deterministic account/vault scope, encrypted item codec and deterministic metadata codec (JVM); storage-authority state machine and snapshot digest (JVM); file-backed interrupted-migration rollback with restart and retry, item/metadata write failures rolling back completely, changed legacy after snapshot marking `CUTOVER_PENDING` without overwriting the snapshot, final cutover merging adds/updates/deletions and committing `ROOM_AUTHORITATIVE` last, process-death-during-cutover rollback and retry, fresh-install `AwaitingInitialSync`, corrupt metadata refusal, concurrent-update revision retry, read-only v1 cache reader leaving the source byte-identical, durable verified cleanup requiring ROOM_AUTHORITATIVE and recording `LEGACY_RETIRED`, and account-email scope separation (P1-12, P1-28..P1-33, P2-14, P2-20..P2-22).
- D-28..D-31 recovery fixes: persistent `item_version_records` surviving journal removal and database reopen (stale sync at or below deleted version rejected); conflict resolution requiring an authoritative server result before reconciliation; historical delivery-ID reuse and delayed/missing-attempt callbacks rejected; Room schema v2 with exported schema and explicit 1→2 migration preserving existing records.
- D-38..D-41 recovery fixes: absence from a legacy snapshot never infers deletion (only confirmed journal deletions or authenticated legacy tombstones set a floor; unexplained missing items are flagged for reconciliation and restored by sync — P1-34); `MIGRATION_1_2` backfills deletion-version records and delivery attempt history from v1 data with a rollback-on-incomplete verification (P1-35, P2-24); exclusive cutover ticket blocks legacy writers, redirects them after Room becomes authoritative and restores routing after restart (P1-36, P1-37, P1-38); one decrypted-content equivalence rule for re-encrypted identical items in sync/cutover/restore (P2-23).

- D-22 screen routing: `VaultStore` storage mode, `SyncBookkeeping` semantics and corrupt-row fail-closed (JVM); Room sync commit with tombstone floors and no floor for unlisted items, re-encryption idempotence, journalled delete confirmed/refused/unknown with next-sync reconciliation and stale-listing protection, accepted-edit recording, authority refusal, scope/account cleanup (`D22RoomPathInstrumentedTest`); signing journal response parsing and digests (JVM) and SIGNED/FAILED/RECONCILIATION_REQUIRED/PROCESSING outcomes, separate delivery, user-confirmed re-signing (`D22SigningJournalInstrumentedTest`).
- D-23 genuine process death: `D23ProcessDeathInstrumentedTest` kills the debug-only `:crashvictim` process with `Process.killProcess` while it holds an open Room transaction (sync commit, deletion confirmation, signing completion), then verifies no partial commit and a successful retry. Requires a debug build on a device/emulator.

- D-23 round 5c: process kill during the first legacy import and during the final cutover (legacy remains the single authority; retry completes); `InterruptedDownloadTest` drops real HTTP transfers (fixed-length and chunked) mid-body and checks the previous document survives with no temp file. Manual cutover trial: `docs/QA_ROOM_CUTOVER.md` (`./gradlew installDebug -PwebauthRoomCutover=true`).
- QA trial round 6: `UnlockFlowPolicyTest` (8) covers live-session, stale-epoch, offline and unlock-result decisions; `D22RoomPathInstrumentedTest.forgettingScopeOrAccountRemovesLocalVaultData` now seeds signing operations, delivery attempts and document publications and verifies scope/account cleanup removes them. Manual 14-step on-device trial completed with fixes (results: `docs/QA_ROOM_CUTOVER-RESULTS.md`).
- Round 7: `D22SigningJournalTest` verifies the account signing scope (`signing:v1`) is independent of the vault key; `D22SigningJournalInstrumentedTest.signingHistorySurvivesKeyRotationButNotAccountDeletion` verifies rotation preserves and account deletion removes signing history; `VaultSyncPolicyTest` covers `listingIsTruncated`; device re-run of steps 11–13 passed on the cutover-on default build.

- Round 8: `RemediationV4Test` covers D-49 explicit-deletion/ambiguous-gap classification; `D22StorageRoutingTest` covers atomic accepted-version/tombstone bookkeeping; `LegacyVaultMigrationInstrumentedTest` reproduces the interrupted edit (versions 11/live 10) through migration and v11 recovery; `D22RoomPathInstrumentedTest` adds D-26 revision-guarded publication, D-44 durable cleanup queue/retry, D-46 delete persistence fault injection, D-50 corrupt-authority and D-51 closed-database fail-closed tests, D-47 signing reconciliation, and listing-sequence reconciliation; `D22SigningJournalInstrumentedTest` adds D-45 decision preservation, D-46 signing persistence fault injection, D-47 status reconciliation, D-52 legacy signing-scope migration and D-48 evidence wording; `RemediationV4InstrumentedTest` holds a cutover ticket and proves D-53 main-looper responsiveness; `DatabaseMigrationInstrumentedTest` covers v1→v3 migration. Real-server suite has 38 passing checks on CT106.

## Known gaps (not yet adequate)

- Automated instrumentation does not drive the system biometric prompt, camera/selfie capture, QR scanner or the public web magic-link sign-in; the S24 run exercised the biometric prompt, camera capture and signing UI manually, and the public verify page was checked headlessly without sign-in. Full web mailbox/magic-link login remains untested in this pass.
- The S24 production Play-signed app cannot be replaced in place by a locally signed APK (Play App Signing key vs local upload key). A real Play-track upgrade smoke remains a release/publication gate; the isolated `.e2e` build was used for device E2E to preserve the production app's pairing data.
- `webauth-vault` account deletion does not yet propagate deletion to `webauth-docs` rows/blobs owned by the same email; QA residue from this run was removed manually with backups.
- No memory-pressure / low-RAM / large-file stress test on a constrained device or emulator.
- Broad exception handling remains in several legacy components and has not yet had a systematic failure-path audit.
- Coverage is measured with instrumentation on API 34 only; the API 26/36 runs verify behaviour, not a merged coverage figure. Application aggregate line coverage (61.3%) and screen coverage are still modest despite meeting the floors.
- No independent security audit; source publication is not an audit.
- Client-side tests cannot establish server-side enforcement, rate limiting or operational security.

## Interpretation

Use these results as a starting baseline and release-gate evidence for the 1.13.3 candidate. Do not treat the green CI run, source publication, coverage floors or signing certificate match as a production-rollout recommendation: production remains **HOLD** pending a fresh external review sign-off and publication approval.
