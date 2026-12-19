# Changelog

All notable changes to the White Rabbit WebAuth Android client are recorded here.

## 1.13.3 (64) — consistency and recovery (development, 2026-12-19)

Unreleased development branch (`release/1.13.3`). Google Play production and `webauth.com.au/source/` remain 1.13.1 (62). Architecture and backend contracts are frozen in `docs/CONSISTENCY_ARCHITECTURE.md` and `docs/BACKEND_CONTRACTS.md`; implementation has started.

### Implemented so far

- **Room storage on by default** on the development branch (`ROOM_CUTOVER_ENABLED` defaults to true after the 14-step on-device trial passed; `-PwebauthRoomCutover=false` is the per-build kill switch). **Q-7**: signing journal recorded against the account, so duplicate-signing protection survives key rotation. Truncation check moved to `VaultSyncPolicy.listingIsTruncated` with tests.
- **QA trial fixes (round 6)**: unlock screen never shown over a live session and unlock never strands `Deriving key…` (Q-1, `UnlockFlowPolicy`); offline with a live session keeps the vault open; unknown signing outcome warning survives the list refresh (Q-3); QA script step 9 corrected (passphrase unlock is online by design, Q-2); Q-6: `forgetScope`/`forgetAccount` now also clear signed-operation, delivery-attempt and document-publication rows. CT106 server blockers Q-4/Q-5 fixed (webauth-docs directory ACL; narrow ModSecurity exception for account deletion). Manual trial now passes all 14 steps.
- **D-23 round 5c**: process-kill tests for legacy import and final cutover; real-socket interrupted-download tests (`VaultApi.receiveDocument` extracted, behaviour unchanged; the test's local HTTP responder uses raw `ServerSocket` because JDK `com.sun.net.httpserver` is unavailable on the Android unit-test compile classpath); on-device cutover trial script `docs/QA_ROOM_CUTOVER.md`; `-PwebauthRoomCutover=true` enables the cutover for a single debug install (default stays off).
- **D-22 durable signing journal** in `DocumentsActivity`: digest-bound PREPARED record before upload, unknown outcomes never auto-resubmitted, duplicate-signing confirmation, delivery recorded separately.
- **D-23 genuine process-death tests**: debug-only `:crashvictim` service killed with `Process.killProcess` mid-transaction (sync commit, deletion confirmation, signing completion).
- **D-22 vault path wired to the repository** (round 5): `VaultStore` storage routing, `SyncBookkeeping` (legacy/Room), single-transaction Room sync commit, journalled durable deletes with next-sync reconciliation, Room recording of accepted edits, scope cleanup on key rotation and account deletion, Room-native scopes after retirement. Production cutover gated by `BuildConfig.ROOM_CUTOVER_ENABLED` (off). New tests: `D22StorageRoutingTest`, `D22RoomPathInstrumentedTest`.
- **Room transactional consistency store** (Room 2.8.5 + KSP): encrypted-payload vault item records, deletion operations, signing operations with separate signing/delivery state, document publication revisions and sync metadata.
- **`VaultRepository`** application-scoped coordinator: canonical operation payload binding (`409 operation_payload_mismatch` semantics), durable deletion intent before submit, transactional confirmation/rejection restoration/reconciliation, monotonic signing and delivery state machines, revision-guarded document publication, local-first eligible item loading with quarantine only for affected unresolved deletions.
- **`AtomicFiles`**: temp file in destination directory, bounded copy, flush + fd sync, atomic move/replace with no delete-then-copy fallback, stale temp cleanup that preserves active files and tolerates clock jumps.
- **Mandatory signing photograph**: client checks non-empty selfie before signing; `VaultApi.signDocument` no longer accepts a null/optional photograph.
- **Error classification foundation**: `TransportErrorClassifier` and transport exception mapping; `VaultApi.request()` and `downloadToFile()` oversized success/error responses are classified as response-too-large, not network failure; document downloads use atomic replacement.
- **Implementation-review fixes D-15 to D-21** (see `docs/DEFECT_REGISTER.md`):
  - D-15: completed downloads validated before atomic replacement (non-empty, Content-Length, optional SHA-256 header, PDF header/EOF); invalid/empty/truncated/HTML content preserves the previous PDF.
  - D-16: deletion confirmation is version-aware (`DELETE ... WHERE version <= confirmedVersion`); newer local version is preserved for reconciliation.
  - D-17: `completeSigning()` persists SIGNED with documentId/resultHash/verifyUrl together; SIGNED cannot be set without result metadata.
  - D-18: delivery cannot progress unless signing is SIGNED; cross-state enforced in the same transaction.
  - D-19: cancellation after submission requires authoritative server confirmation; unknown outcomes remain quarantined.
  - D-20: offline eligible-item lookup is one Room transaction; unknown journal states fail closed and are exposed for recovery.
  - D-21: coroutine cancellation propagates from repository methods instead of being returned as persistence failure.
- **Implementation-review fixes D-24 to D-27 and minor defects** (see `docs/DEFECT_REGISTER.md`):
  - D-24: `markDeletionState()` restricted to intermediate states; dedicated transactional methods for CONFIRMED, REJECTED, RECONCILED and cancellation (`cancelDeletionBeforeSubmission`/`applyAuthoritativeCancellation`).
  - D-25: `ItemVersionPolicy` ordering for rejection restore and general `upsertItem()`: newer applies, older preserves local and records reconciliation, equal identical idempotent, equal different explicit conflict.
  - D-26: Added Android `PdfRendererDocumentValidator` (opens and renders first/last pages; failures preserve existing file) wired into managed document/shared downloads; authoritative revision/digest enforcement still pending backend contract.
  - D-27: delivery IDs/provider message IDs immutable once established; missing provider ID may be filled; conflicting IDs rejected; added `delivery_attempts` history and `startDeliveryRetry()` (only after definitive FAILED, never DELIVERY_UNKNOWN).
  - Removed duplicate `CancellationException` handlers; contradictory duplicate deletion confirmation now triggers `RECONCILIATION_REQUIRED` without deleting local item.
- **Legacy cache → Room migration and storage-authority model** (P1-12, P1-28..P1-33, P2-14, P2-20..P2-22): `LegacyVaultMigration.kt` adds deterministic account/vault scope identity (vault id bound to account + vault key), encrypted local item codec, deterministic metadata codec, snapshot digest, strict `MetadataReadResult` (Valid/Absent/Corrupt with explicit absent-key compatibility policy), and a startup coordinator. `VaultRepository.migrateLegacySnapshot()` verifies a snapshot into Room without claiming authority (`SNAPSHOT_VERIFIED`); a changed legacy source marks `CUTOVER_PENDING` without overwriting the verified snapshot. `cutoverLegacySnapshot()` transactionally merges adds/updates/deletions (recording deletion tombstones), verifies, and commits `ROOM_AUTHORITATIVE` last. A fresh install with no cache returns `AwaitingInitialSync`. `LegacyVaultSource` provides a process-wide gate/revision so cache+metadata capture is consistent and retried if the source changes during commit. `VaultCache.loadReadOnly()` never rewrites legacy v1 entries. `retireLegacyCache()` requires `ROOM_AUTHORITATIVE`, a durable checked cleanup result and confirmed absence before recording `LEGACY_RETIRED`. `VaultFragment.refreshItems()` runs the coordinator after unlock and surfaces cutover/migration pending; production cutover remains gated by `ROOM_CUTOVER_ENABLED=false` until the Room path is verified on a device.
- **Implementation-review fixes D-28 to D-37** (see `docs/DEFECT_REGISTER.md`):
  - D-28: persistent `item_version_records` (highest live/deleted version, confirmed epoch) survive journal removal and DB reopen; `upsertItem()` rejects versions at or below the deleted version (`REJECTED_DELETED`) and eligible reads exclude them.
  - D-29: `CONFLICT -> RECONCILED` removed; `completeDeletionReconciliation()` accepts only CONFIRMED/REJECTED; dedicated transactional `resolveDeletionConflict()` requires an authoritative server result, validates scope/version ordering, updates the item or deletion marker and records the resolution.
  - D-30: `startDeliveryRetry()` rejects any historical delivery ID; outcome callbacks (ACCEPTED/DELIVERY_UNKNOWN/FAILED) must identify the current attempt.
  - D-31: Room schema v2 with exported schema (`app/schemas/.../2.json`) and explicit `MIGRATION_1_2` creating `delivery_attempts` and `item_version_records`; migration test preserves v1 records.
  - D-32..D-37: authority states and final cutover, `AwaitingInitialSync`, strict metadata results, source revision gate/retry, checked durable cleanup, and read-only migration reader.
- **Implementation-review fixes D-38 to D-41** (see `docs/DEFECT_REGISTER.md`):
  - D-38: absence from a legacy snapshot is never treated as deletion. Only a confirmed journal deletion or the legacy app's own authenticated tombstone (`item_versions > item_live_versions`) sets a deletion floor; unexplained missing items get no floor and are listed for reconciliation (`itemsAwaitingReconciliation`, `resolveReconciliationAsDeleted`), then restored by the next sync.
  - D-39: `MIGRATION_1_2` backfills `item_version_records` from v1 items and confirmed deletion operations and copies existing delivery state into `delivery_attempts` as attempt 1; `verifyBackfill` rolls the upgrade back if anything is missing.
  - D-40: exclusive cutover — `LegacyVaultSource` cutover ticket holds writers out during cutover, retires legacy before waking them (waiting writes get `LegacyStoreRetiredException`), the repository rejects a cutover without a held ticket, `performFinalCutover()` is the sole production entry point, and `restoreWriteRouting()` re-applies routing after restart. Vault-epoch updates use a separate account-state path so rollback protection keeps working after retirement.
  - D-41: one `ItemEquivalence` rule decrypts and authenticates both copies before comparing content (sync, cutover, restore, conflict resolution); real differences and tampered ciphertext remain conflicts.
- **Tests**: 140 JVM unit tests and 90 Android instrumentation tests pass on API 34 emulator (including `UnlockFlowPolicyTest`, Q-7 signing-scope and truncation-policy tests, Room repository transaction/state tests, D-22 screen-routing and signing-journal suites, rotation-vs-deletion signing history, file-backed close/reopen recovery, migration/cutover interruption and restart recovery, schema v1→v2 backfill migration, exclusive-cutover concurrency, genuine D-23 process-kill tests at five commit points, five real-socket interrupted-download tests, and PdfRenderer validation); both suites pass with the default cutover-on build and with `-PwebauthRoomCutover=false`. Measured combined coverage 38.5% line / 29.0% branch (up from 38.4% / 28.8%; method 43.4%). The 14-step manual on-device trial passes end to end (see `docs/QA_ROOM_CUTOVER-RESULTS.md`), including a round-7 steps 11–13 re-run on the cutover-on default build; backend failure tests against a real server remain open.
- `docs/CONSISTENCY_ARCHITECTURE.md` and `docs/BACKEND_CONTRACTS.md` added.

### Still open before 1.13.3 release

- Vault list/sync/edit/delete/rotation/account deletion and document signing are wired through `VaultStore`/`VaultRepository`; the 14-step manual on-device trial passes, the server blockers Q-4/Q-5 are fixed, and `ROOM_CUTOVER_ENABLED` is now **true by default** on the development branch (kill switch `-PwebauthRoomCutover=false`; devices already on Room stay on Room). Production remains HOLD pending a fresh review and backend work. Still open: document download revision guards/publication (D-26), backend contracts (operation IDs for deletes and signs, signing status endpoint to settle unknown outcomes, reconciliation/delivery), backend failure tests against a real server, remaining end-to-end P1 regression tests (D-28..D-41 and D-23 repository/migration coverage exists; P1-04/05/14/22 have unit/atomic coverage; end-to-end UI flows remain), delivery outbox/reconciliation server integration; activity refactor; coverage floors/lint baseline/API 26/36 matrix.

## 1.13.2 (63) — reliability update (prepared 2026-12-19)

Source version 1.13.2 (63) is prepared for the next Google Play release. Google Play production remains 1.13.1 (62) until the 1.13.2 rollout completes. This source has not completed an independent security audit or a full device/process-death test programme; see [docs/TESTING.md](docs/TESTING.md) for the measured baseline and known gaps.

### Fixed

- **Device token removed from saved activity state:** `PendingUpload` no longer stores the device token, and `DocumentsActivity.onSaveInstanceState()` does not write it to the Android state bundle. The upload reads the current session token when signing.
- **Cache writes serialised against deletion:** `VaultCacheWriteGate` serialises cache reads/writes with a revision counter and a mutex. A confirmed delete invalidates older writers and waits for any in-flight write before saving the new list; stale refreshes cannot overwrite the deleted cache. `VaultFragment` also checks the revision before applying cache/UI changes.
- **Cache failures are surfaced:** `VaultCache.load()` raises `VaultCacheException` instead of returning an empty list when an existing cache cannot be decrypted or parsed. `VaultFragment` shows the problem and still tries the server; a legacy migration write failure no longer discards loaded items.
- **Document and photograph memory use reduced:** uploads build their multipart body by streaming to a private temp file (`MultipartBody`) and upload with fixed-length streaming; selfie and photo comparison use files instead of byte arrays; document/shared downloads stream directly to files. Limits: 30 MB document, 10 MB photo, 4 MB JSON, 50 MB raw download.
- **Document I/O extracted:** private staging, download targets and stale-file cleanup moved into `DocumentFileStore`.
- **Earlier 1.13.2 fixes retained:** off-main-thread file/cache I/O, bounded IO helpers, deletion cache update, push-token deduplication, pending signing/QR saved state, vault cache migration/fallback handling.

### Added

- 65 JVM unit tests (including `VaultCacheWriteGateTest`, `MultipartBodyTest`, `DocumentFileStoreTest`) and 9 Android instrumentation tests (`VaultCacheInstrumentedTest`, `DocumentFileStoreInstrumentedTest`, `DocumentsActivityLifecycleTest`).
- JaCoCo coverage reporting (`jacocoTestReport`) and `scripts/coverage-summary.py`. Measured baseline on the prepared tree: **12.2% combined line coverage / 11.3% branch coverage** (unit + emulator instrumentation). Coverage is low and is reported as a baseline, not a quality claim.
- `lintDebug` now passes (remaining issues are warnings); Android CI runs unit tests + lint + coverage and a separate API 34 emulator instrumentation job.
- Architecture overview, threat-model summary, testing notes and release-provenance documentation.

## 1.13.1 (62) — initial public release (2026-12-19)

- Initial public MIT source release of the native Android client: encrypted vault, paired-device management, sign-in approval, document authentication, QR sharing and service status.
- Published at <https://webauth.com.au/source/> and <https://github.com/smillie79/webauth-android>.
