# Frozen backend contracts (v3)

These contracts are step 1 of 1.13.3 and must be implemented/verified on the private backend before or alongside client work. Central rule: **an operation failing is not the same as the application being unable to determine whether it succeeded.** Every ambiguous outcome has an explicit state and recovery path.

## 1. Common operation contract

### 1.1 Operation identity and payload binding

Every mutating operation carries a client-generated unique `operation_id` and a canonical payload fingerprint (`payload_hash`, SHA-256 of canonical encoding) bound to its original:

- authenticated account ID and vault ID;
- operation type (`delete_item`, `sign_document`, etc.);
- target item/document identifier;
- document content digest (SHA-256 of uploaded document and required evidence, including signing photograph);
- relevant request parameters (title, location, share settings, etc.);
- base version/revision where applicable;
- operation-specific fields (deletion tombstone version, photo digest, etc.).

Server rules:

1. **Identical retry:** same `operation_id` and identical bound payload -> return existing operation/current state; never create a second side effect.
2. **Different payload with same ID:** return typed **`409 operation_payload_mismatch`**; do not modify the original operation and do not process the new payload.
3. **Cross-account/vault reuse:** reject with typed conflict/forbidden; operation IDs are not reusable outside their original account/vault.
4. **Simultaneous duplicates:** first durable insertion wins; concurrent duplicates return the same operation; one side effect.
5. **Completed resubmission:** same bound payload returns the completed result/states; no reprocessing.

### 1.2 Operation records and status query

- Persist the operation record **before** acknowledging/starting side effects; survives server restart.
- Record includes operation ID, type, account/vault, payload hash/binding fields, signing state, delivery state, deletion state/result where applicable, result IDs, error code/reason, timestamps.
- `GET /v1/operations/{operation_id}` returns the record/current states without mutating state.
- State transitions are monotonic. Clients ignore older states; terminal states never regress (P2-16).
- Unknown history/unavailable server returns typed `operation_not_found`, `operation_expired` or `history_unavailable` rather than an ambiguous 500 where possible.

### 1.3 Retention and expired/unknown operations

- Deduplication evidence (operation ID -> payload hash/outcome pointer) is retained under an agreed policy: proposal minimum 400 days for signing/deletion operations or account lifetime; documented and configurable.
- Full results may have shorter retention than minimal dedupe evidence.
- After retention expiry, status returns typed `operation_expired` if a tombstone exists; otherwise `operation_not_found` or `history_unavailable`.
- **Client rule:** expired/unknown signing or deletion operation ID is **never automatically resubmitted**. It enters explicit recovery (`RECONCILIATION_REQUIRED`), retains local evidence/staged files per retention policy, explains uncertainty, and requires explicit user action/reconciliation. No blind retry (P1-19).

### 1.4 Transport error semantics

Stable HTTP statuses/codes with small JSON bodies: 401 authentication expired; 403 not authorised; 404 not found; 409 conflict (`operation_payload_mismatch`, `version_conflict`, `state_conflict`); 422 validation failure (including missing required signing photo); 429 rate limited with Retry-After; 5xx temporary/unknown server failure. Client bounds success and error bodies; oversized body is invalid/oversized response, never network failure.

## 2. Deletion contract

### 2.1 States

| State | Meaning |
|---|---|
| `INTENT` | Client durably recorded intent before submission. |
| `SUBMITTED` | Client attempted submission; outcome may be unknown. |
| `CONFIRMED` | Server confirmed deletion/tombstone; local transactional update pending or complete. |
| `RECONCILIATION_REQUIRED` | Outcome uncertain (timeout, lost response, process death, server ambiguity); query before retry. |
| `REJECTED` | Server definitively rejected deletion; restore authoritative item and communicate reason. |
| `CONFLICT` | Version/state conflict; fetch authoritative item/version, restore/refresh, explain. |
| `CANCELLED` | Explicitly cancelled before a definitive server delete; restore item visibility. |
| `RECONCILED` | Local and server states proven consistent; completed journal entry may be removed. |

### 2.2 Client protocol

1. Durably record `INTENT` + operation ID + payload binding in the transactional store. **If this write fails, do not submit deletion.**
2. Submit with `operation_id`, payload fingerprint, base version and tombstone payload/version.
3. Record response transactionally with local cache:
   - success -> `CONFIRMED`, remove/quarantine item and update version/tombstone in one Room transaction;
   - definitive rejection -> `REJECTED`, restore authoritative item, show reason;
   - conflict -> `CONFLICT`, fetch authoritative item/version, restore/refresh and explain;
   - timeout/lost response/kill -> `RECONCILIATION_REQUIRED`, keep intent.
4. Startup/network return: reconcile unresolved intents asynchronously via status query/sync:
   - server applied -> complete `CONFIRMED` local transaction;
   - server not applied/rejected -> restore authoritative item or explicit retry/cancel;
   - unknown/expired -> keep explicit recovery state; never resubmit blindly.
5. `RECONCILED` after agreement; remove journal entry only then.

### 2.3 Server semantics

- Idempotent by operation ID + payload binding; different payload with same ID is `409 operation_payload_mismatch`.
- Simultaneous same-item deletes with different operation IDs: deterministic; one applies, other returns same confirmed outcome or typed conflict/current tombstone; no resurrection.
- Simultaneous different-item deletes both apply.
- Operation/tombstone records survive server restart and item-row removal for retention window.
- Definitive rejection includes typed code/reason so client can restore authoritative item and explain.

### 2.4 Cache visibility

- While unresolved (`INTENT`/`SUBMITTED`/`CONFIRMED` pending local completion/`RECONCILIATION_REQUIRED`), exclude affected item from normal cache view and identify pending/quarantined where UI explains.
- `REJECTED`, resolved `CONFLICT` in favour of existing item, or `CANCELLED` -> restore authoritative item, clear/complete marker, communicate why deletion failed.
- Unaffected items remain available offline.

## 3. Signing and delivery contract

### 3.1 Separate state axes

**Signing state**

| State | Meaning |
|---|---|
| `PREPARED` | Client durably recorded operation, payload binding, staged document/photo and operation ID before submit. |
| `PROCESSING` | Server acknowledged/durably queued/processing the signing operation. |
| `SIGNED` | Server produced signed document/result; signing complete permanently. |
| `FAILED` | Definitive signing failure with reason; no signed result. |
| `RECONCILIATION_REQUIRED` | Client cannot determine outcome (lost response, process death, unknown/expired history, server restart ambiguity); query/reconcile, never blind resubmit. |

**Delivery state**

| State | Meaning |
|---|---|
| `NOT_REQUESTED` | No delivery attempted (or signing not complete). |
| `QUEUED` | Server durably recorded delivery job in transactional outbox. |
| `SENDING` | Delivery worker/provider attempt in progress. |
| `ACCEPTED` | Mail service definitively accepted message (provider message ID/acceptance evidence recorded); terminal success. |
| `DELIVERY_UNKNOWN` | Ambiguous: provider may or may not have accepted; reconcile with mail service/provider; not treated as success or failure. |
| `FAILED` | Definitive delivery failure before acceptance or exhausted definitive failure; retry delivery only if policy allows; never re-sign. |

### 3.2 Server requirements

1. Signing submission idempotent by operation ID + payload binding (document digest, photo digest, title/location parameters).
2. Duplicate simultaneous submissions: one signing operation; others return same record/state.
3. Signing operation durable before processing; server restart resumes or transitions to `PROCESSING`/`RECONCILIATION_REQUIRED`; completed resubmission returns same `SIGNED` result, never re-signs.
4. Server independently validates required non-empty signing photograph and returns 422.
5. Signed result persists independently of delivery (document id, hash, verify URL, signature metadata, timestamps).
6. **Delivery outbox:** on signing success + requested email, create delivery record transactionally with stable `delivery_id` and signed-doc reference. Worker attempts tracked; include stable message/idempotency identifier where mail infrastructure supports it.
7. **Acceptance ambiguity:** if mail server accepts but service crashes before recording `ACCEPTED`, recovery marks `DELIVERY_UNKNOWN` until reconciled with mail service/provider logs/message ID. Do not send duplicate merely because confirmation lost; do not falsely report delivered. P1-20.
8. `FAILED`/`DELIVERY_UNKNOWN` leaves signing `SIGNED`; user can download/forward; retry delivery without re-signing.
9. Status query returns both signing and delivery states + result/delivery IDs/reasons.
10. Do not promise exactly-once external email if provider cannot guarantee idempotency; promise at-most-once attempt with explicit reconciliation and no re-signing.

### 3.3 Required failure outcomes

| Failure point | Required final state |
|---|---|
| Kill before submit | `PREPARED` remains; staged files/op ID persist; explicit recovery; no automatic duplicate. |
| Lost response / kill after submit | `RECONCILIATION_REQUIRED`; query status by operation ID; never blind resubmit. |
| Simultaneous duplicate submit | Same operation; one signing result; one logical delivery record. |
| Server restart during processing | Durable op resumes or `RECONCILIATION_REQUIRED`; completed result not lost. |
| Signing completed, email fails | Signing `SIGNED`, delivery `FAILED`; result downloadable; retry delivery only. |
| Mail accepted then service crashes before recording | Delivery `DELIVERY_UNKNOWN`; reconcile with provider; no silent duplicate; expose uncertainty. |
| Completed operation resubmitted | Same `SIGNED` result and delivery state; no re-sign. |
| Missing/empty photograph | Client stops; server independently rejects validation. |
| Operation history expired/unknown | Explicit recovery; no automatic resubmission. |

## 4. Document download revision contract

- List/download/verify responses include authoritative document `revision`/version and content digest where applicable.
- Client stores highest published revision per document in transactional store.
- Download completes to unique temp file; before publication compare completed revision to current authoritative/published revision:
  - older than current -> discard temp, report superseded, do not publish;
  - newer -> atomically publish and update published revision/metadata in one logical step;
  - same revision -> idempotent only if digest matches, else conflict.
- Publication lock/revision check stops older completion overwriting newer PDF (P1-22). Revision metadata is authoritative from server.

## 5. Offline startup and reconciliation

- Local eligible records load independently of network; startup never blocks on reconciliation.
- Unresolved operations are persisted/surfaced; only records directly affected by unresolved deletion are quarantined; unaffected entries remain usable offline.
- Reconciliation runs asynchronously on connectivity/startup/resume; repeated process termination during recovery is safe/idempotent (P2-13).
- UI shows pending/recovery state, not an indefinite loading screen; unknown/expired operations explained and never auto-resubmitted.

## 6. Account/vault scope

Every operation bound to authenticated account/vault; account change or vault rotation invalidates pending operations and rejects old responses/writes; server rejects operation ID reuse across accounts/vaults; client store scopes records by vault/account generation.

## 7. Server work items (explicit)

1. Operation table with payload binding, idempotency, status query, retention/expiry typed responses and monotonic states.
2. Deletion endpoint with operation ID, deterministic concurrent/tombstone semantics and restart durability.
3. Signing durable queue/processing, idempotency and mandatory photo enforcement.
4. Transactional delivery outbox with stable delivery ID, mail-service acceptance reconciliation and `DELIVERY_UNKNOWN`.
5. Document revision in list/download/verify responses.
6. Stable error codes/statuses and small error bodies.
7. Contract tests for duplicate simultaneous requests, payload mismatch, server restart, completed resubmission, accepted-before-crash email, expired history, out-of-order states.

## Implementation status (CT106, 2026-12-20)

- **Files:** `/opt/webauth-vault/app.py`, `/opt/webauth-docs/mobile.py`, `/opt/webauth-docs/database.py`,
  `/opt/webauth-docs/main.py`; host mirror `/usr/local/sbin/lmv-webauth-mail-log-sync` + cron
  `/etc/cron.d/lmv-webauth-mail-log-sync`.
  Backups: `/root/webauth-round8-backup-20261219/` and `/root/webauth-round9-backup-20261220/` on CT106.
  Services restarted and active.
- **Operation records/idempotency:** `vault_operations` (deletes) and `mobile_operations` (signing) store operation ID,
  account/owner, kind, independent server payload hash, client payload hash, state, HTTP status, stored response,
  document/item IDs, error code/reason, timestamps. Clients `>= 1.13.3` must send `operation_id` + `payload_hash`
  (sign/delete validation returns 422 `operation_id_required` / `operation_payload_hash_required` for missing IDs;
  older clients remain compatible). Same operation ID + identical payload returns the stored result without a second
  side effect; different payload returns `409 operation_payload_mismatch`; reuse from another account returns
  `409 operation_scope_mismatch` (status query `403 operation_forbidden`). Signing reserves a `PROCESSING` row before
  side effects; delete mutation and completion commit in one `BEGIN IMMEDIATE` transaction. Entries older than
  `WEBAUTH_OPERATION_RETENTION_DAYS` (default 400) return `410 operation_expired` and are never reprocessed on retry.
- **Signing completion and crash truth (S-1):** `documents.operation_id` is written in the same transaction as the
  signed document, outbox row and `mobile_operations SIGNED` completion. A helper resolves a PROCESSING operation
  from a document carrying its operation ID; `record_operation_failure` never overwrites SIGNED and derives SIGNED
  if the document exists. Startup sweep and the status query perform the same resolution; only a stale
  (`WEBAUTH_SIGN_PROCESSING_STALE_SECONDS`, default 300) PROCESSING row with no document becomes FAILED
  (`signing_processing_expired`, HTTP 409). Completed resubmission returns the original signed document.
- **Delete retry after rotation (S-2):** stored operation lookup happens before `require_vault_epoch`, so a retry
  with the previous epoch returns the stored result; any new mutation still fails 409 on a stale epoch.
- **Status query:** `GET /v1/operations/{operation_id}` (signed device auth) returns vault delete operations or proxies
  to docs `GET /api/mobile/operations/{operation_id}` for signing; returns typed `404 operation_not_found` and
  `503 history_unavailable`. Signing status includes `signing_state`, `delivery_state`, `delivery_id`, `message_id`,
  `provider_message_id`, `delivery_attempts`, `document_id`, live `result`, `http_status`, `error_code`, `reason`.
  The vault proxy also forwards `POST /v1/documents/{doc_id}/delivery/retry`.
- **Signing-photo enforcement:** `/api/mobile/documents/sign` independently rejects a missing/empty/unreadable photo
  (422 `signing photo required`/400).
- **Document revisions and identifiers (D-26/D-55/D-57):** `documents.revision` defaults to 1 (existing rows migrated);
  `update_document_signature` increments it; list/get/verify include `revision`; signed-download responses include
  `X-WebAuth-Document-Revision`. Server document routes validate the server-issued UUID identifier contract
  (`400 invalid document id`). The Android client requires the revision header, stores completed downloads at immutable
  account/document/revision paths, verifies the physical digest before trusting an idempotent record and before
  offering a file for forwarding (`resolvePublishedDocument`), and removes only unreferenced files during cleanup.
  Client filenames are SHA-256-derived, so distinct identifiers/accounts cannot collide.
- **Transactional delivery outbox (P1-20, §3.2.6–10):** `delivery_outbox` and `delivery_attempts` are created by
  `db.init_db()`. Signing commits document + outbox (`QUEUED`, stable `delivery_id`, stable Message-ID, signed path,
  recipient, mode) + operation completion atomically; no email is sent before that commit. A background worker claims
  one due job at a time (`SENDING`, attempt row), sends via SMTP, records `ACCEPTED` with the SMTP Queue-ID, or
  `FAILED` for pre-acceptance errors (`smtp_connect_failed`, `smtp_recipients_refused`, `smtp_rejected_*`). A
  disconnect/timeout after DATA becomes `DELIVERY_UNKNOWN`; startup marks any `SENDING` row left by a restart
  `DELIVERY_UNKNOWN` and never auto-resends it. The worker reconciles `DELIVERY_UNKNOWN` from
  `/var/lib/webauth-docs/provider-mail.log` (mirrored every minute from CT135 Postfix logs by exact Message-ID) and
  records provider evidence/Queue-ID. `POST /api/mobile/documents/{doc_id}/delivery/retry` allocates a **new**
  delivery ID only after definitive `FAILED` and never re-signs; `DELIVERY_UNKNOWN` returns 409
  `delivery_reconciliation_required`. `POST /api/mobile/deliveries/{delivery_id}/reconcile` runs provider-log
  reconciliation on demand. Signing state stays `SIGNED` regardless of delivery outcome.
- **Client delivery reconciliation:** `SignResponse` parses `delivery_state`, `delivery_id`, `delivery_status` and
  `provider_message_id`; `VaultRepository.persistSigningOutcome` records the server delivery ID/state and immutable
  provider ID; `reconcilePendingSignings` includes SIGNED rows with QUEUED/SENDING/DELIVERY_UNKNOWN delivery and calls
  `reconcileSigningDelivery` with monotonic state validation (new delivery ID accepted only after FAILED).
  `SigningOutcomeMessages.signed` maps queued/sending, accepted, delivery-unknown and failed evidence, and the
  document list labels queued/sending/unconfirmed delivery.
- **Verification (2026-12-20):** 38 round-8 regression checks + 28 review-follow-up real-server checks pass on CT106
  (66 total). Scripts/logs: `/root/webauth_round8_real_tests.py` (+ `.log`),
  `/root/webauth_round8_review_real_tests.py` (+ `.log`). The review suite runs signing tests against temporary docs
  instances using a closed loopback SMTP port or a loopback STARTTLS SMTP sink (no live email), forces SMTP failure
  with a separate DB, verifies signed document/download/status/retry semantics, verifies provider-log reconciliation
  without resend, SIGKILLs the temporary docs service after document commit and verifies SIGNED recovery, exercises
  startup/status PROCESSING reconciliation, proves S-2 stale-epoch retry ordering, and rejects malformed document
  identifiers with 400. The older regression script is guarded against accidental live-email reruns.
