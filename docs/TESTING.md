# Testing and known gaps

This page records what is tested, how it is run, and what is still missing. It is intentionally conservative: a green build is not evidence of production readiness or security assurance.

## How tests run

| Layer | Command | Location |
|---|---|---|
| JVM unit tests | `./gradlew testDebugUnitTest` | `app/src/test/` |
| Android lint | `./gradlew lintDebug` | Android lint report |
| Coverage report | `./gradlew jacocoTestReport` | `app/build/reports/jacoco/jacocoTestReport/` |
| Instrumentation tests | `./gradlew connectedDebugAndroidTest` (requires a device/emulator) | `app/src/androidTest/` |
| Debug build | `./gradlew assembleDebug` | `app/build/outputs/apk/debug/` |

CI runs unit tests, lint, unit coverage and a debug build, plus a second job on an Android 14 (API 34) emulator that runs instrumentation tests and produces a combined coverage report.

## Current baseline (2026-12-20)

- **163 JVM unit tests** pass (including `ScreenPolicyTest` (17) and the D-57 `DocumentFileStoreTest` collision/account tests).
- **115 Android instrumentation tests** pass on an Android 14 API 34 emulator (including R-3, R-4/R-5 cross-account cleanup and fresh-folder retention, D-55 immutable publication/idempotent digest repair/real process-death after file publication before commit, D-56 scheduling-failure and serialized queue tests, and D-57 on-disk collision/cleanup tests).
- **28 review real-server checks** pass on CT106 using temporary docs instances and a loopback STARTTLS SMTP sink (script `/root/webauth_round8_review_real_tests.py`, log alongside), including rejection of malformed server document identifiers. The **38 round-8 regression checks** passed before the old live-email script was guarded against accidental reruns. The review suite sends **no live email**, so it creates no mail-gateway bounce notices in `ian@` or `admin@webauth.com.au`.
- **Measured combined coverage:** 41.3% line, 32.6% branch, 41.6% instruction, 46.6% method (JaCoCo, unit + instrumentation, 1.13.3 development branch). The policy classes (`SyncScreenPolicy`, `ScreenFeedbackPolicy`, `DownloadRevisionPolicy`) are at 100% line coverage; component floors remain open for the screens/activity.
- **Cutover default:** `ROOM_CUTOVER_ENABLED` is `true` by default; both test suites also pass with `-PwebauthRoomCutover=false` (kill switch).
- **Lint:** `lintDebug` passes with warnings remaining (the report currently has hundreds of pre-existing warnings; warnings are not yet cleaned up or baselined).
- Signing verification: release APK/AAB signing certificate matches the Play release key (`C69D59C3…51321E`).

High-coverage areas include `BoundedIo` (100% lines), `MultipartBody` (100%), `PushTokenPolicy` (100%), `VaultCachePolicy` (100%), `VaultCacheWriteGate` (93.8%), `VaultCache` (95.7% with instrumentation), and `DocumentFileStore` companion logic (100%). `VaultFragment` and `DocumentsActivity` remain largely uncovered (activity is ~20% lines; fragment ~0%).

## What the tests cover now

- Bounded stream/file reads and oversize rejection.
- Multipart body construction, SHA-256 matching, header sanitisation and temp-file cleanup on failure.
- Cache-write revision gate, stale-writer rejection and delete-writer ordering.
- Vault cache round-trip, corrupt-cache exception instead of empty list, wrong-key rejection (instrumentation, AndroidKeyStore).
- Private file staging, delete scoping and stale cleanup (instrumentation).
- Document file name sanitisation and traversal rejection.
- `DocumentsActivity` recreation, pending upload state restoration and absence of the device token from saved activity state (instrumentation).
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

- Genuine OS process death is now covered by `D23ProcessDeathInstrumentedTest` at five commit points (sync commit, deletion confirmation, signing completion, legacy import and final cutover) using the debug-only `:crashvictim` process — a real `Process.killProcess` while a transaction or migration is in flight, followed by reopen and retry. The 14-step manual on-device trial (`docs/QA_ROOM_CUTOVER.md`, results in `docs/QA_ROOM_CUTOVER-RESULTS.md`) passed on 2026-12-19 after the Q-1..Q-6 and server fixes. Real-server operation/revision/outbox failure tests now pass against CT106; remaining are physical-device hardware biometrics, API 26 matrix and full end-to-end UI checks.
- No memory-pressure / low-RAM / large-file stress test on a constrained device or emulator.
- Real-server interrupted-operation/duplicate/idempotency/restart tests are covered (38 regression + 28 review checks), but full end-to-end UI flows against a live backend are not automated. The review suite uses temporary docs instances and a loopback SMTP sink; live-email tests require a disposable mail path and are guarded. Document publication has a genuine process-death test after file publication and before DB commit (D-55), plus on-device repair/cleanup and D-56/D-57 tests.
- No instrumentation coverage for biometric prompt, camera/selfie capture, QR scanner or the full signing flow.
- `VaultFragment` sync/delete routing and `DocumentsActivity` signing/download publication are wired through `VaultStore`/`VaultRepository`; the first screen-decision refactor pass moved sync/tombstone/rollback/migration/status logic, outcome wording/refresh policy and download-revision checks into unit-tested policy objects. Screen classes still render many paths that are exercised only by the manual 14-step trial, not full UI automation. `ROOM_CUTOVER_ENABLED` is true by default on the development branch (kill switch `-PwebauthRoomCutover=false`); production remains HOLD.
- Broad exception handling remains in several legacy components and has not yet had a systematic failure-path audit.
- `DocumentsActivity` and `VaultFragment` remain large; document downloads are revision-guarded, published to immutable revision paths through `VaultRepository`, digest-verified before forwarding, and backend operation-ID/signing-status/idempotency/delivery-outbox/document-ID contracts are implemented and verified on CT106 (66 real-server checks total: 38 regression + 28 review). Remaining: further screen/activity refactor, physical-device hardware biometrics/API 26/end-to-end gates and component coverage floors.
- Coverage floors from the 1.13.3 specification (repository 90%, deletion journal 95%, atomic files 95%, signing coordinator 90%, error classification 95%, sync controller 90%, DocumentsActivity 60%, VaultFragment 70%, aggregate 35%) are not yet enforced.
- No independent security audit; source publication is not an audit.
- Client-side tests cannot establish server-side enforcement, rate limiting or operational security.

## Interpretation

Use these results as a starting baseline for incremental coverage and failure-path work. Do not treat the green CI run, source publication or signing certificate match as a production-rollout recommendation.
