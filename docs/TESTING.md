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

## Current baseline (2026-12-19)

- **108 JVM unit tests** pass.
- **64 Android instrumentation tests** pass on an Android 14 API 34 emulator.
- **Measured combined coverage:** 35.5% line, 27.0% branch, 36.6% instruction, 41.1% method (JaCoCo, unit + instrumentation, 1.13.3 development branch). Still below the component coverage floors; no threshold is enforced yet (coverage uplift was not pursued, per review guidance).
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

## Known gaps (not yet adequate)

- No genuine OS process-death test yet: configuration-change recreation and a file-backed Room close/reopen recovery test are present, but the repository suite uses a live database object/in-memory tests and cannot close the P1 process-death requirement. Test descriptions in `DEFECT_REGISTER.md` are qualified accordingly.
- No memory-pressure / low-RAM / large-file stress test on a constrained device or emulator.
- No end-to-end network interruption, retry, timeout or server-integration tests against a test backend.
- No instrumentation coverage for biometric prompt, camera/selfie capture, QR scanner or the full signing flow.
- `VaultFragment` sync/decrypt/deletion and UI paths are not covered in instrumentation; its migration hook is exercised through the coordinator suite rather than the fragment, and reads/writes still use the legacy encrypted cache. The exclusive cutover (`performFinalCutover`) and post-restart routing (`restoreWriteRouting`) are implemented and tested at repository/coordinator level but are not yet invoked in production — do not enable the cutover until screen writes go through Room. Most of `DocumentsActivity` UI and sharing flows are untested.
- Broad exception handling remains in several legacy components and has not yet had a systematic failure-path audit.
- `DocumentsActivity` remains large (~1,540 lines) and most network/UI flows are not yet wired to `VaultRepository`; backend contract implementation/verification, production wiring of the final cutover and legacy retirement after reads move to Room, and most end-to-end P1 process-death tests remain open.
- Coverage floors from the 1.13.3 specification (repository 90%, deletion journal 95%, atomic files 95%, signing coordinator 90%, error classification 95%, sync controller 90%, DocumentsActivity 60%, VaultFragment 70%, aggregate 35%) are not yet enforced.
- No independent security audit; source publication is not an audit.
- Client-side tests cannot establish server-side enforcement, rate limiting or operational security.

## Interpretation

Use these results as a starting baseline for incremental coverage and failure-path work. Do not treat the green CI run, source publication or signing certificate match as a production-rollout recommendation.
