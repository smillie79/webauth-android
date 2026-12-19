# Tracked defect register — implementation findings (post-freeze)

Architecture frozen at v3 on 2026-12-19. Existing open defects D-01 to D-14 are in `01-REMAINING-DEFECTS.md`. This register tracks post-freeze findings from implementation review. Status values: `OPEN`, `IN_PROGRESS`, `FIXED`, `VERIFIED`, `DEFERRED`, `WONTFIX`.

## D-15 to D-21 (implementation review, 2026-12-19)

| ID | Severity | Area | Finding / evidence | Consequence | Fix / verification | Status |
|---|---|---|---|---|---|---|
| D-15 | High | Atomic publication | `AtomicFiles.kt` validated copy exceptions but not completed content before atomic move. Empty/truncated/HTML responses could replace a valid PDF. | Valid legal document could be replaced by an invalid one. | Added `DocumentValidation` (non-empty, Content-Length, optional SHA-256 header, PDF header/EOF structure) and validation hook in `AtomicFiles` before move; `VaultApi.downloadToFile` validates completed temp before replacement. Tests: `DocumentValidationTest`, `AtomicFilesTest.validationFailureBeforeMovePreservesPreviousFileAndRemovesTemp`. | FIXED (unit tests) |
| D-16 | High | Deletion versioning | `VaultRepository.applyDeletionConfirmation()` deleted by item id without comparing local version to confirmed deletion version; duplicate-confirmation branch deleted unconditionally. | Delayed confirmation v11 could delete a newer authoritative item v12. | Added `deleteIfVersionAtMost` DAO; confirmation preserves item and records `RECONCILIATION_REQUIRED`/`newer_local_version` when local version > confirmed; duplicate branch uses version-aware delete. Test: `newerLocalItemVersionIsPreservedWhenOlderDeletionConfirmationArrives`. | FIXED (instrumentation) |
| D-17 | High | Signing result | `updateSigningState()` could set SIGNED without documentId/resultHash/verifyUrl. | Repository could report SIGNED with no result. | `updateSigningState(SIGNED)` now rejected; dedicated transactional `completeSigning(operationId, documentId, resultHash, verificationUrl)` persists result+SIGNED together; rejects blank/conflicting duplicate completions; identical repeats idempotent. Tests in `VaultRepositoryInstrumentedTest.signingAndDeliveryStatesAreSeparateAndNeverRegress` and file-backed recovery test. | FIXED (instrumentation) |
| D-18 | High | Delivery gating | Delivery transitions did not check signing completion; repository allowed PREPARED+ACCEPTED, FAILED+QUEUED, PROCESSING+SENDING. | Delivery could advance independently of signing. | `updateDeliveryState` now rejects any non-NOT_REQUESTED transition unless signing state is SIGNED; cross-state checked in same Room transaction. Test: `deliveryCannotAdvanceBeforeSigningCompletion`. | FIXED (instrumentation) |
| D-19 | High | Deletion cancellation | State machine allowed SUBMITTED/RECONCILIATION_REQUIRED -> CANCELLED unconditionally; cancelled no longer quarantines item. | Unknown-outcome deletion could reveal a stale password. | `DeletionStateMachine.canTransition(..., authoritativeCancellation=false)` allows unconditional CANCELLED only from INTENT; SUBMITTED/RECONCILIATION_REQUIRED require authoritative server confirmation; unresolved states remain quarantined. Tests: `ConsistencyModelsTest.deletionStateMachineHandlesRejectionRestorationAndQuarantine`, `submittedDeletionCannotBeCancelledWithoutAuthoritativeConfirmation`. | FIXED (unit + instrumentation) |
| D-20 | Medium | Offline snapshot | `eligibleLocalItems()` used two separate queries; unknown journal states were silently not quarantined. | Concurrent change between reads could produce inconsistent offline view; corrupt journal state could reveal affected item. | `eligibleLocalItems`/`quarantinedItemIds` now run one Room transaction; unknown/corrupt states fail closed (quarantined) and `unknownDeletionStates()` exposes explicit recovery condition. Test: `unknownJournalStateIsQuarantinedAndExposedForRecovery`. | FIXED (instrumentation) |
| D-21 | Medium | Coroutine cancellation | Repository methods caught `Exception` including `CancellationException` and returned persistence failure. | Cancellation could be misreported as storage error and not propagate. | All repository catch blocks rethrow `CancellationException` before general persistence failure. Test: `coroutineCancellationIsPropagatedNotReportedAsPersistenceFailure`. | FIXED (instrumentation) |

## Tests and claims qualification

| ID | Finding | Current status |
|---|---|---|
| D-22 | New repository not integrated throughout the running app: `VaultFragment`, `SecurityActivity`, `DocumentsActivity` signing/deletion flows, legacy cache migration, backend contracts and physical revision enforcement remain legacy/unwired. | OPEN — next implementation order: migration + restart recovery, VaultFragment/SecurityActivity integration, signing/delivery coordination, verified backend contracts, real file publication/interrupted-download tests. |
| D-23 | Earlier in-memory repository tests only reconstruct repository/claim metadata; they do not prove Android process-death persistence or end-to-end failure survival. | IN PROGRESS — added `VaultRepositoryFilePersistenceTest` (real file-backed Room DB: persist, close, reopen from disk, recover outstanding deletion/signing/publication); genuine process termination, real file publication and backend failure tests remain open. Test descriptions are qualified in `docs/TESTING.md`. |

## Current verification (after D-15 to D-21 fixes)

- 83 JVM unit tests pass; 26 Android instrumentation tests pass on API 34 emulator.
- `lintDebug` passes; debug and signed release/AAB builds pass.
- Combined coverage: 23.8% line / 18.6% branch (up from 22.7% / 17.1%; still below component floors).
- Production release remains **HOLD**; no tag or Play/site publication.
