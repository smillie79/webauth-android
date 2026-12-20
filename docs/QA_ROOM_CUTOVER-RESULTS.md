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

## Round 8 review follow-up verification (2026-12-20)

- **Android:** 107 instrumentation tests pass on API 34 emulator with the default cutover-on build and with
  `-PwebauthRoomCutover=false`; 145 JVM unit tests pass. Added: R-2 publication-failure consistency, outbox
  queued/deferred delivery recording, delivery-only status reconciliation, DELIVERY_UNKNOWN unresolved wording,
  provider-ID/attempt checks and delivery-monotonicity regression coverage.
- **Real server (CT106):** **26 review checks** pass via `/root/webauth_round8_review_real_tests.py` (log
  `/root/webauth_round8_review_real_tests.log`) and the **38 round-8 regression checks** still pass via
  `/root/webauth_round8_real_tests.py`. Review checks force SMTP failure on a temporary docs instance with a separate
  DB, verify signing stays SIGNED with delivery FAILED and the signed PDF downloadable, verify retry uses a new
  delivery ID without re-signing, prove DELIVERY_UNKNOWN refuses blind retry and reconciles to ACCEPTED from a
  provider Message-ID/Queue-ID log line without re-sending, SIGKILL the main docs service after document commit and
  verify SIGNED recovery, verify startup/status PROCESSING reconciliation, and prove S-2 stale-epoch retry ordering.
- **Server deployment:** CT106 services active; pre-change backups in `/root/webauth-round9-backup-20261220/`.
  Host mirror `/usr/local/sbin/lmv-webauth-mail-log-sync` (cron every minute) writes
  `/var/lib/webauth-docs/provider-mail.log` from CT135 Postfix logs.
- **Build/quality:** `lintDebug` passes; debug/release APK and release AAB builds pass; combined coverage
  **40.4% line / 30.6% branch / 40.5% instruction / 44.6% method**.
- Production remains HOLD pending a fresh review pass, physical-device hardware-biometric/API 26/end-to-end UI
  gates and D-42 component coverage floors. No tag, Play or `/source/` publication has been made.

## Round 9 screen refactor verification (2026-12-20)

- **Android:** 162 JVM unit tests pass (including 17 new `ScreenPolicyTest` tests for `SyncScreenPolicy`,
  `ScreenFeedbackPolicy` and `DownloadRevisionPolicy`); 108 instrumentation tests pass on API 34 emulator with the
  default cutover-on build and with `-PwebauthRoomCutover=false`. Added `r3PublicationRecordsSurviveVaultKeyRotation`,
  proving account-scoped publication records and the D-26 supersede guard survive vault-scope cleanup after key rotation.
- **Real server (CT106):** **27 review checks** pass via `/root/webauth_round8_review_real_tests.py` (log
  `/root/webauth_round8_review_real_tests.log`). The script now runs every signing test against temporary docs
  instances using either a closed loopback SMTP port or a loopback STARTTLS SMTP sink; it sends no live email and
  generates no mail-gateway bounce notices. The **38 regression checks** passed earlier; that live-email script is now
  guarded against accidental reruns. Existing bounce notifications were moved out of `ian@` and `admin@` INBOXes to
  `Test-Bounces-20261220`.
- **Build/quality:** `lintDebug` passes; debug APK, signed release APK and signed release AAB builds pass; combined
  coverage **41.1% line / 32.0% branch / 41.3% instruction / 46.3% method**. The three policy classes are at 100% line
  coverage. Production remains HOLD pending a fresh review pass, physical-device hardware-biometric/API 26/end-to-end
  UI gates, further screen/activity coverage and D-42 component floors. No tag, Play or `/source/` publication has
  been made.

## Round 10 review fixes verification (2026-12-20)

- **Android:** 163 JVM unit tests and 113 instrumentation tests pass on API 34 emulator with the default cutover-on
  build and with `-PwebauthRoomCutover=false`. Added D-55 immutable publication, physical-digest repair and
  committed-reference resolution tests; D-56 scheduling-failure, serialized-queue and restart-durability tests;
  D-57 colliding-identifier/account path and cleanup tests; and the genuine process-death scenario
  `killedAfterDocumentFilePublicationBeforeCommitKeepsCommittedRevision` (kill after immutable revision-2 file
  publication and before the database commit; old revision record/file stay intact and the orphan is cleaned).
- **Real server (CT106):** **28 review checks** pass via `/root/webauth_round8_review_real_tests.py` (log alongside),
  including server rejection of a malformed document identifier (400 `invalid document id`). The 38 regression
  checks remain as before; the review suite sends no live email and produced zero new bounce notices.
- **Server:** CT106 `webauth-docs` adds UUID document-ID validation (`_valid_document_id`) on document routes; backup
  in `/root/webauth-round10-backup-20261220/` (plus prior round-9 backup). Services active and `/healthz` OK.
- **Build/quality:** `lintDebug` passes; debug APK, signed release APK and signed release AAB builds pass; combined
  coverage **41.3% line / 32.6% branch / 41.6% instruction / 46.6% method**. Production remains HOLD pending fresh
  review, physical-device hardware-biometric/API 26/end-to-end gates, D-42 component floors and remaining screen
  refactor. No tag, Play or `/source/` publication has been made.

## R-4/R-5 cleanup follow-up verification (2026-12-20; `ab5985b`)

- **Android:** 163 JVM unit tests and 115 instrumentation tests pass on API 34 emulator with default cutover and
  `-PwebauthRoomCutover=false`. Added `r11CleanupKeepsPublicationsOfEveryAccountOnTheDevice` (R-4: startup cleanup
  preserves committed publication paths for every account on the device, not just the signed-in account) and
  `r11CleanupKeepsFreshEmptyFolderForAnInFlightPublication` (R-5: a fresh empty folder reserved by an in-flight
  download survives cleanup, while stale empty folders and folders emptied by the pass are removed).
- **Build/quality:** `lintDebug`, debug APK, signed release APK and signed release AAB pass; combined coverage
  **41.3% line / 32.6% branch / 41.6% instruction / 46.6% method**.
- **Server/real-server:** unchanged from round 10 (28 safe review checks + 38 regression checks; zero new bounces).
- Production remains HOLD; no tag, Play or `/source/` publication.

## D-42 coverage floors, API matrix and S24 E2E verification (2026-12-20)

- **Android tests:** 167 JVM unit tests pass; 135 instrumentation tests pass on API 34 (default and
  `-PwebauthRoomCutover=false`), API 36 (default) and API 26 (default and kill-switch). API 26 exposed a test-only
  `ByteArrayOutputStream.toString(Charset)` call in `LocalHttpServer`; replaced with `String(toByteArray(), charset)`.
- **Screen split and coverage:** `DocumentScreenText`, `VaultAuthScreens`, `VaultLobbyScreen` and
  `VaultStatusScreens` extracted from the two large screens. Combined JaCoCo coverage is **61.3% line / 47.7% branch /
  61.3% instruction / 62.6% method**. All D-42 component floors pass via `scripts/coverage-floors.py` (VaultRepository
  90.5%, deletion journal 98.7%, atomic replacement 100%, signing coordinator 97.8%, error classification 100%, sync
  controller 94.3%, DocumentsActivity 79.7%, VaultFragment 87.0%, aggregate 61.1% line on the floor script).
- **S24 physical E2E (Android 17, SM-S928B):** run against an isolated signed release build (`au.com.webauth.e2e`,
  same source and certificate) because the S24's Play-installed production app (1.13.1 (62)) is signed by Google Play
  App Signing and cannot be replaced in place by the local upload key without uninstalling and erasing pairing data.
  The production app was left untouched. Passed: one-time code pairing, vault creation, Room cutover, login
  add/search/delete, fingerprint enable + biometric unlock, passphrase unlock, PDF upload/sign with selfie capture,
  PAdES/hash verification, signed PDF download, privileged legal QR share create/register/revoke, and account
  deletion returning to Pair. Email delivery failure was expected for the QA address (no mailbox). The public
  verify link returned HTTP 200 in headless Chromium; web magic-link sign-in was not exercised.
- **Release/offline/residue smoke:** signed R8-minified release APK installed on API 34 emulator and launched in
  airplane mode; Home and Vault/Pair rendered, More → About showed `Version 1.13.3 (64)`, no crash, and the release
  cache held only `oat_primary` (no temp/signed-document residue).
- **Server D-58:** S24 account deletion exposed a `DELETE /v1/account` 500 from `FOREIGN KEY constraint failed` when
  `vault_operations` existed. Fixed on CT106 (`app.py`, backup `/root/webauth-round11-backup-20261220/`) by deleting
  `push_tokens`, hint-linked `device_link_codes`, `browser_hints`, `vault_operations` and existing dependants in
  FK-safe order; added `AccountDeletionForeignKeyTest` and corrected a pre-existing `TombstoneTest` call. Server suite:
  55 run / 54 pass / 1 skipped. QA rows were removed from `webauth-docs` with a backup; cross-service deletion
  propagation remains open.
- Production remains **HOLD**: no tag, Play or `/source/` publication. Remaining gates: fresh external review
  sign-off, Play-signed upgrade smoke, web mailbox/magic-link E2E and docs-service deletion propagation.

## Security assessment response verification (2026-12-20)

- **KAT before/after dependency upgrade:** the new `VaultCryptoTest.argon2idMatchesReferenceKnownAnswers` passed on
  BouncyCastle 1.78.1 before the upgrade and again on 1.86; both pinned outputs match the reference Argon2id v1.3.
- **OSV:** 5 advisories for `org.bouncycastle:bcprov-jdk18on:1.78.1`, 0 for `1.86`; Echo Chamber T35 checks 118
  dependencies and reports no known OSV vulnerabilities.
- **Build tooling:** BouncyCastle 1.86 ships Java 25 multi-release classes (major 69); JaCoCo was pinned to 0.8.16 in
  both AGP's `android.jacoco.version` and the Gradle test JaCoCo extension, fixing debug instrumentation transforms.
- **Tests after fixes:** 168 JVM unit tests pass; 135 instrumentation tests pass on API 34 (default and kill switch),
  API 26 (default and kill switch) and API 36 (default). `lintDebug` passes; signed release APK and AAB build with
  release key `C69D59C3…51321E` and manifest `allowBackup=false`, `fullBackupContent=false`,
  `dataExtractionRules=@xml/data_extraction_rules`, `usesCleartextTraffic=false`.
- **Companion pin check:** S24 Play-installed Comsend 0.9.77 uses Google Play app-signing certificate
  `AF9FB764D432EEB2335A7498DAEE93DE8EBEB127AFF51CAB202BA0E5BE78C027` (added to `ServiceIdentityRules` alongside the
  sideload certificate); Play-installed CPD Points matched the existing `B46D37BE…4A6F94` pin.
- **Echo Chamber re-scan:** findings fell from 12 to 9 (BouncyCastle, `DataExtractionRules` and `ExportedService`
  lint findings resolved); the remaining 9 are exactly the accepted items in
  `docs/SECURITY_ASSESSMENT_DISPOSITIONS.md`. Executor controls 11/11; T35 PASS; scan remains `FAILED` only because
  accepted findings have no machine disposition, awaiting release-owner sign-off.
- Production remains **HOLD**; no tag, Play or `/source/` publication.
