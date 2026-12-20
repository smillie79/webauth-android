# Frozen client architecture — WebAuth 1.13.3

This architecture is frozen at v3. Implementation begins against it. Change control: new findings go into `DEFECT-REGISTER.md`; only a finding that fundamentally invalidates this design reopens the architecture.

## Core principle

Persistence, synchronisation, recovery and delivery are one consistency problem. The system distinguishes:

1. an operation **failed definitively**;
2. an operation **succeeded definitively**;
3. the application **cannot determine** whether it succeeded (`RECONCILIATION_REQUIRED` / `DELIVERY_UNKNOWN` / unresolved deletion `CONFLICT`/unknown).

That distinction is explicit in the database, backend contract, Android client state and UI.

## Components

### VaultRepository (application-scoped singleton)

Owns the Room database, cache/transaction coordination, vault/account scope binding, operation journal, reconciliation runner and repository read/write APIs. Activities/fragments never open the cache or mutate persistent item/sync state directly.

Responsibilities:

- open/migrate Room; hold old SharedPreferences cache until migration verified;
- serialised revision/mutex for cache/database access across the whole process;
- bind operations to vault/account identity, key fingerprint and epoch;
- expose flows/results for items, deletions, signing operations, delivery state and sync metadata;
- load eligible local items independently of network and quarantine only affected items;
- run asynchronous reconciliation for unresolved operations when connectivity returns;
- monotonic state transitions; reject out-of-order regressions.

### Room transactional store (encrypted sensitive fields)

Database `webauth_consistency.db` (versioned, explicit migrations). Minimal tables/entities:

- `vault_items`: item id, type, encrypted payload, version, format, live version, account/vault scope.
- `deletion_operations`: operation_id (PK), item_id, base_version, vault/account scope, payload_hash, state (`INTENT`, `SUBMITTED`, `CONFIRMED`, `RECONCILIATION_REQUIRED`, `REJECTED`, `CONFLICT`, `CANCELLED`, `RECONCILED`), server version/tombstone id, `listing_sequence` (durable server-listing boundary replacing device clock), reason code/message, created/updated timestamps.
- `signing_operations`: operation_id (PK), payload_hash, document digest, photo digest, document metadata, vault/account scope, signing state (`PREPARED`, `PROCESSING`, `SIGNED`, `FAILED`, `RECONCILIATION_REQUIRED`), delivery_id, delivery state (`NOT_REQUESTED`, `QUEUED`, `SENDING`, `ACCEPTED`, `DELIVERY_UNKNOWN`, `FAILED`), staged file reference, result ids/hash/url, error/reason, `user_decision`/`replacement_operation`/`decision_timestamp` (separate explicit sign-again decision), timestamps.
- `delivery_attempts` or delivery fields: stable delivery_id, provider message id, attempt count, last attempt, state/reason.
- `sync_metadata`: account/vault scope, epoch, known ids, high-water markers, last sync markers, migration markers.
- `document_publications`: document id, authoritative revision, content digest, local filename, published timestamp.

All transactions that modify dependent records run in a single Room `withTransaction` (item removal + deletion state + version metadata; signing state + delivery record; publication revision + metadata).

### State machines (monotonic)

- Deletion: see `06-BACKEND-CONTRACTS.md` §2.1; terminal `RECONCILED` after agreement; `REJECTED`/`CONFLICT` restore authoritative item.
- Signing: `PREPARED` -> `PROCESSING`/`RECONCILIATION_REQUIRED` -> `SIGNED`/`FAILED`; `SIGNED` is terminal for signing.
- Delivery: `NOT_REQUESTED` -> `QUEUED` -> `SENDING` -> `ACCEPTED`/`DELIVERY_UNKNOWN`/`FAILED`; `DELIVERY_UNKNOWN` resolves to `ACCEPTED` or `FAILED` after reconciliation; never feeds back to signing state.
- Reject any incoming state older than current monotonic state; terminal sign/delivery states never regress (P2-16).

### Operation payload binding

A pure `OperationPayload` encoder computes canonical fields and SHA-256 covering account/vault, type, object id, content digest, parameters and base version. Client stores it with operation ID; server enforces same binding. Same ID + same payload = idempotent retry; same ID + different payload = `409 operation_payload_mismatch`, original untouched (P1-18).

### Network/transport layer

Single response reader/classifier for JSON, raw and file downloads:

- hard byte limit on success and error bodies;
- `TooLargeException` -> response-too-large/invalid response, never network;
- classify timeout/disconnect, HTTP status/machine code, malformed/oversized JSON;
- typed outcomes consumed by repository/UI.

`VaultApi` endpoints accept/return operation IDs, payload hashes, states, revisions and status query; contract-faithful fake transport used in tests.

### File publication (AtomicFiles)

- Unique temp file in destination directory, bounded stream copy, flush + `FileDescriptor.sync()`, validation.
- Revision/digest check before publication; older revision rejected/discarded.
- Atomic move (`ATOMIC_MOVE` + `REPLACE_EXISTING`); if atomic replacement cannot be guaranteed/fails, preserve existing destination and report failure. Never delete-then-copy.
- Concurrent publications serialised per destination and guarded by revision; final file always complete valid newest revision (P1-14, P1-22).
- Active staged files referenced by persisted operations are never removed by age/clock cleanup; cleanup only unowned stale temps and must tolerate clock moving forward/backwards (P2-08, P2-10, P2-15).

### Signing coordinator and delivery UI

- Requires readable non-empty selfie; persists `PREPARED` operation/payload/staged files before submit.
- Post-submit uncertainty -> `RECONCILIATION_REQUIRED` + status query; never blind retry.
- Email/delivery handled independently; `SIGNED` remains; delivery `DELIVERY_UNKNOWN` shown as uncertain with reconciliation, not as success or definitive failure; retry delivery does not re-sign.
- Process death/recreation/upgrade resume via repository state; corrupt journal fails closed and quarantines evidence.

### Startup and reconciliation

- Load eligible local records immediately, regardless of connectivity.
- Mark unresolved operations; quarantine only affected items.
- Reconcile asynchronously on connectivity/startup/resume; idempotent/repeatable if repeatedly killed.
- No indefinite loading screen; offline flight mode keeps unaffected vault usable.

### UI error taxonomy

Distinct user states for: network unavailable (offline banner), authentication expired (reauth/lock), access denied, server error, invalid/oversized response, cache/transaction corruption, pending reconciliation, delivery unknown, deletion rejected/conflict/cancelled. Consistency warnings take precedence over generic offline text; cancellation propagates.

## Migration plan

1. Create Room database and migration marker; keep existing `VaultCache`/`VaultPrefs` data untouched.
2. Import legacy cache items/versions into Room inside a transaction; mark legacy adapter read-through only if needed while migration incomplete.
3. Verify record counts/decryption; commit `migration_verified` marker transactionally.
4. New writes/reads use Room; old cache becomes backup/read-only; cleanup of old store is separate, retryable, and if cleanup fails the new DB remains authoritative (P2-14).
5. Kill during migration leaves old store intact; next start completes idempotently or continues legacy path (P1-12).
6. Existing review/verification flows that cannot yet use Room remain on legacy path only behind repository adapter, tracked in `DEFECT-REGISTER.md`.

**Implementation status (2026-12-19):** steps 1–3 and 5 are implemented in `data/LegacyVaultMigration.kt` and `VaultRepository` with the explicit authority model (D-32..D-37): `StorageAuthorityState` (`NOT_STARTED`, `IMPORTING`, `SNAPSHOT_VERIFIED`, `CUTOVER_PENDING`, `ROOM_AUTHORITATIVE`, `LEGACY_RETIRED`) and its monotonic state machine. `migrateLegacySnapshot()` verifies a snapshot into `SNAPSHOT_VERIFIED` only (never authoritative); a changed legacy digest marks `CUTOVER_PENDING` without overwriting the verified snapshot; `cutoverLegacySnapshot()` transactionally merges adds/updates/deletions (including persistent `item_version_records` tombstones), verifies every item, and commits `ROOM_AUTHORITATIVE` last. Fresh installs with no legacy cache return `AwaitingInitialSync`. Legacy metadata is read strictly (`MetadataReadResult` Valid/Absent/Corrupt; absent keys follow the explicit compatibility policy and corrupt keys block migration). `LegacyVaultSource` provides a process-wide gate and revision for consistent cache+metadata capture with retry on concurrent change, and `VaultCache.loadReadOnly()` never rewrites the source. `retireLegacyCache()` requires `ROOM_AUTHORITATIVE`, a checked durable clear result and confirmed absence before recording `LEGACY_RETIRED`; production cleanup and the final cutover are controlled by `BuildConfig.ROOM_CUTOVER_ENABLED`, which is **true by default** on `release/1.13.3` since round 7 (14-step on-device trial passed; `-PwebauthRoomCutover=false` is the per-build kill switch; production HOLD; step 4, D-22). Round-7 Q-7: signing journal uses the account scope `VaultScopeIdentity.forSigning(email)` (`signing:v1`), independent of the vault key, so signing history and duplicate-signing warnings survive key rotation and are removed only by account deletion; listing-truncation detection is `VaultSyncPolicy.listingIsTruncated`. Round-5 D-22/D-23 wiring: screens route via `VaultStore`/`VaultRepository` — Room sync commits bookkeeping, authenticated tombstones and items in one transaction; deletes use the durable journal with next-sync reconciliation; `DocumentsActivity` records digest-bound signing attempts before upload and never auto-resubmits unknown outcomes; debug-only `:crashvictim` tests kill the process mid-transaction and verify rollback/retry (D-23). Round-5c adds process-kill coverage during legacy import and final cutover, real-socket interrupted-download tests preserving the previous copy, `-PwebauthRoomCutover=true` for a single trial debug install, and the manual on-device trial script `docs/QA_ROOM_CUTOVER.md` (the gate for enabling the cutover by default). Room schema is version 2 with an exported schema and an explicit `MIGRATION_1_2` creating `delivery_attempts` and `item_version_records`, including the D-39 backfill of deletion-version and delivery history with rollback-on-incomplete verification. Round-4 fixes: absence from a legacy snapshot never creates a deletion floor without authoritative evidence (D-38 `AbsentItemClassifier`; unexplained items are listed for reconciliation and restored by sync); the cutover requires a held `LegacyVaultSource.CutoverTicket` that freezes legacy writers, retires legacy before waking them and is restored after restart (`performFinalCutover` / `restoreWriteRouting`, D-40); and `ItemEquivalence` compares decrypted authenticated content, not ciphertext bytes, for sync/cutover/restore (D-41).

**Round 8 implementation status (2026-12-19):** Room schema is v3 with exported `3.json` and `MIGRATION_2_3` (signing decision columns and `deletion_operations.listing_sequence` default 0). Operation IDs and payload binding are enforced server-side on CT106 (vault deletes + document signs; independent server payload hash, `409 operation_payload_mismatch`/`operation_scope_mismatch`, `410 operation_expired`, `GET /v1/operations/{id}` proxy). The server also exposes authoritative document `revision` in list/download/verify and requires a signing photo. Client fixes D-44..D-53 are implemented: durable cleanup retries; separate user sign-again decisions over preserved unknown outcomes; transactional signing/delivery result writes with explicit pending outcomes; evidence-based UI wording; explicit `item_deleted_versions` evidence and atomic accepted-version/tombstone bookkeeping; fail-closed storage authority; signing-scope refusal and legacy-scope migration; suspending legacy-gate IO and an upgrade/recovery UX; and durable listing-sequence deletion reconciliation. See `DEFECT_REGISTER.md` for tests and verification.

**Round 8 review follow-up and delivery outbox (2026-12-20):** R-1 closes the remaining no-identity→legacy fallback after retirement; R-2 writes the document-publication record before replacing the file. Server S-1 now stamps `documents.operation_id` atomically, commits document + outbox + signing completion together, never marks a document-backed operation FAILED, and resolves PROCESSING from the document at startup/status (only stale document-less rows fail with `signing_processing_expired`); S-2 returns the stored delete result before the epoch check while keeping new mutations epoch-checked. The contract's delivery outbox is live on CT106: `delivery_outbox`/`delivery_attempts`, stable delivery ID and Message-ID, background worker, SMTP Queue-ID acceptance, crash-safe `DELIVERY_UNKNOWN`, CT135 Postfix-log mirror reconciliation by Message-ID, new-ID retry only after definitive FAILED, and no re-signing on delivery failure. The Android client now parses server delivery state/id/provider ID, reconciles delivery-only pending rows with monotonic D-27 validation, shows queued/uncertain/failed evidence, and keeps signing and delivery axes separate. See `DEFECT_REGISTER.md` and `BACKEND_CONTRACTS.md` for current verification.

**Round 9 screen refactor (D-42/R-3, 2026-12-20):** pure policy objects now own the decisions previously embedded in screens: `SyncScreenPolicy` (tombstone authentication/injection verdicts, rollback detection, format-migration eligibility, unverified-item last-good merge, sync summary/offline/integrity text), `ScreenFeedbackPolicy`/`ScreenFeedback` (delete/signing/publication wording, severity and refresh behaviour), and `DownloadRevisionPolicy` (D-26 revision checks). `VaultFragment` and `DocumentsActivity` only render the policy result. R-3 routes document publication records through the account scope (`signingScope()`), so vault key rotation no longer discards the revision guard. Policy classes are at 100% line coverage; screen classes remain large and still need further refactor/UI-path coverage.

**Round 10 publication, cleanup and identifier hardening (D-55/D-56/D-57, 2026-12-20):** published signed documents live at immutable revision-specific paths `signed-documents/accounts/account-<sha256(account scope)>/documents/document-<sha256(documentId)>/revision-N.pdf`; the validated file is persisted before the database reference commits, and a crash in between leaves the old record/file intact with the new file unreferenced. Idempotent publication verifies the physical digest and repairs a missing/mismatched immutable file only from a validated download; `resolvePublishedDocument()` verifies the committed path and digest before `DocumentsActivity` offers the file for forwarding, and startup cleanup preserves every account publication reference while removing unreferenced files. Cleanup obligations are committed before cleanup is attempted, every preference commit is checked, queue writes are serialized, and `CleanupOutcome` reports `SchedulingFailed` separately. `DocumentIdentifierPolicy` enforces the client path-safe identifier contract and CT106 validates server-issued UUID document IDs. R-4/R-5 (`ab5985b`): startup cleanup loads all publication paths across every account on the device (`allPublishedDocumentPaths()`), and removes only empty folders that are stale or that the same pass emptied, preserving fresh folders reserved by an in-flight download.

## Modules/files (target)

- `data/db/` — Room database, entities, DAOs, migrations.
- `domain/consistency/` — operation payload hashing, state machines, deletion outcomes, delivery states, error taxonomy, revision policy.
- `data/repository/` — `VaultRepository`, deletion journal coordinator, signing coordinator, sync controller, publication coordinator.
- `io/AtomicFiles` — temp/fsync/atomic replacement.
- `net/` — centralized response reader/classifier and contract endpoints.
- UI controllers/ViewModels — thin Activities/Fragments, dialogs restored by operation/result state.

## Change control

- No new features in 1.13.3.
- New findings -> `DEFECT-REGISTER.md` with ID, severity, evidence, owner, target release.
- Reopen architecture only if a finding invalidates the transactional operation model, separate signing/delivery states, payload binding, atomic revision publication, or offline-safe reconciliation.
