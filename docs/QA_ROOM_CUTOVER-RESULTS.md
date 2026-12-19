# Manual on-device Room cutover trial — results (2026-12-19)

**Build:** `./gradlew installDebug -PwebauthRoomCutover=true`
(generated `BuildConfig.ROOM_CUTOVER_ENABLED = true`; default build remains `false`).

**Device:** emulator `wr-enrol-test`, Android 14 (API 34), x86_64.
**Account:** throwaway `ian+qa-d22-20261219@white-rabbit.com.au` (deleted at step 14).
**Code at final re-run:** `release/1.13.3` with QA round-6 patch + Q-6 cleanup fix.
No production cutover setting was changed; production remains HOLD.

## Final result

All 14 steps pass after the round-6 app fixes (Q-1..Q-3), the Q-4/Q-5 server fixes, and the
Q-6 cleanup fix found during the first step-14 run.

| Step | Final result | Evidence |
|---|---|---|
| 0 | PASS | Baseline cutover-off build synced one login with legacy cache present; ledger snapshot verified, then `CUTOVER_PENDING` after item added. |
| 1 | PASS | Trial install over baseline: status `local store upgraded`; DB `ROOM_AUTHORITATIVE`; `vault_items` 1; legacy cache still present. |
| 2 | PASS | Next sync: `Synced · 1 items`; authority `LEGACY_RETIRED`; legacy cache gone; same item. |
| 3 | PASS | Edit saved; Room item version incremented 1→2. |
| 4 | PASS | Add login saved; list showed 2 items; 2 Room rows. |
| 5 | PASS | Online delete gone; `deletion_operations` empty; `highest_deleted_version` set. |
| 6 | PASS | Airplane-mode delete hidden with `Delete sent but not confirmed …`; journal row `SUBMITTED`; item row retained. |
| 7 | PASS | Airplane mode off + sync: item reappeared, journal empty; online delete removed it and set deletion floor. |
| 8 | PASS | Force-stop during unlock/sync and relaunch: no crash; sync completed with correct counts. |
| 9 | PASS | 9a: with vault unlocked, airplane mode on + Home→Vault keeps the vault open, shows Room item and `Offline · showing cached items`. 9b: force-stop/relaunch offline gives the designed passphrase-unlock message `You're offline. Connect to the internet and try again.` (fingerprint unlock works offline by design; not enrolled in this run). |
| 10 | PASS | Force-stop/relaunch edit: saved (version +1); no `LegacyStoreRetiredException`. |
| 11 | PASS | Key rotation on CT106 succeeded, then returning to Vault opened directly with the new key — no unlock screen and no `Deriving key…` stall; Home→Vault again also stayed open. DB: new scope `LEGACY_RETIRED`, 1 item, old scope rows gone. |
| 12 | PASS | Signed `qa-doc2.pdf`; UI `1 document`, `WebAuth Personal signature · emailed · photo`; DB `SIGNED`, delivery `ACCEPTED`, document id, result SHA-256 and verify URL stored. Second sign of same PDF showed `Already signed`; CANCEL left one signing record. Signing response captured (see below). |
| 13 | PASS | Airplane mode on during upload of `qa-doc3.pdf`: warning `The signing outcome is unknown … It will not be retried automatically. Check your documents before signing again.` stayed on screen through the list refresh; DB `RECONCILIATION_REQUIRED / transport_failure`. Signing same PDF again showed `May already be signed`. |
| 14 | PASS (with Q-6 fix) | `DELETE /vault-api/v1/account` returned 200; throwaway account and devices removed on CT106 (0/0); app returned to `Pair this device`. First live run exposed leftover `signing_operations` (2) and `delivery_attempts` (1) rows; fixed (Q-6) and covered by Room instrumentation test for all tables. |

## Signing response observed (step 12)

CT106 `webauth-docs` returns HTTP 201 JSON:

```json
{
  "document": {
    "id": "…",
    "signed_sha256": "…",
    "verify_url": "https://auth.webauth.com.au/d/…?k=…",
    "title": "…", "filename": "…", "sha256": "…", "signature_cert_sha256": "…",
    "status": "…", "signature_type": "…", "signature_time": "…",
    "email_sent_at": "…", "delivery_status": "…", "owner": "…",
    "identity_tier": "personal", "verified_name": "", "verified_firm": "",
    "verified_juris": "", "verified_status": "", "signature_level": "WebAuth Personal signature",
    "selfie_captured": true
  },
  "emailed": true,
  "delivery_status": "…",
  "delivery_detail": "…",
  "identity": { }
}
```

The app parsed nested `document.id`, `document.signed_sha256` and `document.verify_url` plus
top-level `emailed`; it recorded `SIGNED` / `ACCEPTED` with an email delivery attempt.

## Fixes applied during/after the first trial

**App**
- **Q-1 (high):** unlock screen no longer shown over a live session; `UnlockFlowPolicy` handles every
  unlock result (live session, stale epoch, session changed, detached) and restores controls/error;
  fingerprint path uses a live session. `UnlockFlowPolicyTest` (8 JVM tests).
- **Q-2 (script):** passphrase unlock remains online by design; offline live session stays open;
  step 9 script corrected.
- **Q-3 (medium):** `DocumentsActivity.refreshDocuments(preserveStatus = true)` after an unknown
  outcome keeps the warning on screen.
- **Q-6 (medium, found in step 14):** `forgetScope()`/`forgetAccount()` now clear
  `signing_operations`, `delivery_attempts` and `document_publications` as well as items, versions,
  deletion journal and metadata; covered by `D22RoomPathInstrumentedTest`.

**Server (CT106)**
- **Q-4:** added ACL `u:webauth-docs:rwx` on `/opt/webauth-docs` (owner/group unchanged); restarted
  `webauth-docs`. WAL/SHM now created, `/healthz` 200, `/v1/documents` and sign 200.
  Backup: `/root/webauth-docs-acl-before-20261219.txt`; rollback: `setfacl -x u:webauth-docs /opt/webauth-docs`.
- **Q-5:** added exact `location = /vault-api/v1/account` in
  `/etc/nginx/sites-enabled/100-auth.webauth.com.au.vhost` with `SecRuleRemoveById 949110` only for
  that route; `nginx -t` and reload succeeded; DELETE now reaches the vault backend. Backup:
  `100-auth.webauth.com.au.vhost.bak-qa-modsec-20261219`; rollback: restore backup and reload nginx.

## Environment note

The AVD originally had `hw.camera.front = none`; it was temporarily set to `emulated` for the step-12
selfie capture and restored to `none` after the trial.

## Round 7 re-check (steps 11–13, default cutover-on build, 2026-12-19)

Build: normal `./gradlew installDebug` (generated `ROOM_CUTOVER_ENABLED = true`). Fresh throwaway
account `ian+qa-r7-20261219@white-rabbit.com.au`; deleted at the end.

- **Step 11 — PASS:** signed `qa-r7a.pdf` before rotation → DB `signing_operations` row under
  `vault_id = signing:v1`, state `SIGNED`, delivery `ACCEPTED`. Rotated the vault key without
  restarting the app, returned to Vault: opened directly with the new key, new vault scope
  `LEGACY_RETIRED`, old scope gone, item intact. The signing record survived unchanged under
  `signing:v1`.
- **Step 12 — PASS (Q-7):** signing `qa-r7a.pdf` again after rotation still showed `Already signed`
  (proving the account-scoped journal survived rotation); CANCEL left exactly one signing record.
- **Step 13 — PASS:** airplane mode during upload of `qa-r7c.pdf` kept `The signing outcome is
  unknown … It will not be retried automatically …` on screen; DB has one `SIGNED/ACCEPTED` and one
  `RECONCILIATION_REQUIRED/transport_failure` row, both `vault_id = signing:v1`. Signing `qa-r7c.pdf`
  again showed `May already be signed`.
- **Account deletion cleanup — PASS:** `DELETE /vault-api/v1/account` returned 200; server account
  and devices 0; app Room tables all 0 (`vault_items`, `signing_operations`, `delivery_attempts`,
  `sync_metadata`, `item_version_records`, `document_publications`).

Verification at round 7: **140 JVM tests** and **90 Android instrumentation tests** pass with the
default cutover-on build and with `-PwebauthRoomCutover=false`; `lintDebug` and debug/signed
release/AAB builds pass; coverage 38.5% line / 29.0% branch (39.1% instruction, 43.4% method).

## Round 8 verification (automated + real server, 2026-12-19)

- **Android:** 102 instrumentation tests pass on API 34 emulator with the default cutover-on build and with
  `-PwebauthRoomCutover=false`; 143 JVM unit tests pass. Added coverage: D-49 interrupted-edit migration callback
  (versions 11/live 10 → v11 recoverable), D-50 corrupt authority, D-51 closed DB, D-45 sign-again history, D-46
  persistence fault injection (signing and deletion), D-47 status reconciliation, D-48 evidence messages, D-52 legacy
  signing-scope migration, D-53 held cutover main-looper responsiveness, D-26 revision-guarded publication, D-44 durable
  cleanup queue/retry, schema v1→v3 migration, listing-sequence deletion reconciliation.
- **Real server (CT106 `webauth-vault` + `webauth-docs`):** 38 checks pass via `/root/webauth_round8_real_tests.py`
  (log `/root/webauth_round8_real_tests.log`): concurrent duplicate delete/sign, payload mismatch, cross-account reuse,
  completed resubmission, server restart durability, expired operation typing, signing status direct and via vault proxy,
  vault-proxy multipart signing idempotency, document revision list/download/verify, durable PROCESSING operation across
  restart, mandatory operation ID for 1.13.3 and mandatory signing photo.
- **Build/quality:** `lintDebug` passes; debug/release APK and release AAB builds pass; combined coverage 39.8% line /
  29.4% branch / 39.7% instruction / 44.2% method.
- The manual 14-step on-device trial was not repeated after round 8; round 8 changes are covered by the automated
  instrumentation suite and real-server checks. Production remains HOLD.
