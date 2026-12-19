# Changelog

All notable changes to the White Rabbit WebAuth Android client are recorded here.

## 1.13.3 (64) — consistency and recovery (development, 2026-12-19)

Unreleased development branch (`release/1.13.3`). Google Play production and `webauth.com.au/source/` remain 1.13.1 (62). Architecture and backend contracts are frozen in `docs/CONSISTENCY_ARCHITECTURE.md` and `docs/BACKEND_CONTRACTS.md`; implementation has started.

### Implemented so far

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
- **Legacy cache → Room migration** (P1-12, P2-14): `LegacyVaultMigration.kt` adds deterministic account/vault scope identity (vault id bound to the vault key, so key rotation starts a fresh scope), encrypted local item codec (ciphertext/nonce only), deterministic metadata codec and a startup coordinator. `VaultRepository.migrateLegacySnapshot()` imports items and preference metadata in one Room transaction, decrypts and compares every stored item before writing the durable `migration_verified` marker last, rolls back on interruption, is idempotent after verification and fails closed on duplicate conflicts or an unrecognised marker. The legacy cache is never modified by migration; `retireLegacyCache()` is a separate retryable cleanup allowed only after verification, and a cleanup failure leaves Room authoritative. `VaultFragment.refreshItems()` runs the coordinator once the vault is unlocked; failure leaves the legacy path in use and surfaces "Local consistency store migration pending".
- **Tests**: 91 JVM unit tests and 45 Android instrumentation tests pass (including Room repository transaction/state tests, file-backed close/reopen recovery, legacy migration interruption/restart/cleanup recovery, and PdfRenderer validation); measured combined coverage 28.8% line / 21.9% branch (up from 26.8% / 20.5%). In-memory/component tests are qualified in `docs/TESTING.md`; genuine process-death/end-to-end failure tests remain open.
- `docs/CONSISTENCY_ARCHITECTURE.md` and `docs/BACKEND_CONTRACTS.md` added.

### Still open before 1.13.3 release

- Wire `VaultFragment`, `SecurityActivity` and `DocumentsActivity` network/signing/deletion flows fully through `VaultRepository` and Room (reads/writes still use the legacy encrypted cache; migration cleanup is therefore not yet invoked in production); server operation/reconciliation/delivery contracts and tests; remaining P1-01..P1-23 end-to-end regression tests (P1-08/09/10/15/17/18/20/21/22/23 have repository/unit coverage; P1-12/P2-14 have migration recovery coverage; P1-04/05/14/22 have unit/atomic coverage; end-to-end process-death and UI flows remain); delivery outbox/reconciliation server integration; activity refactor; coverage floors/lint baseline/API 26/36 matrix.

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
