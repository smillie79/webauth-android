# On-device trial: Room cutover (D-22)

Manual trial of the vault screens on the Room path before `ROOM_CUTOVER_ENABLED`
is turned on by default. Run it on an emulator or test device with a **test
account** (step 12 deletes the account). Record the result of every step.

## Setup

```sh
# Baseline: legacy storage only (cutover off for this install)
./gradlew installDebug -PwebauthRoomCutover=false

# Trial build: the normal build (cutover is on by default since 2026-12-19)
./gradlew installDebug
```

### Inspecting the local database

The database uses WAL, so copy all three files together:

```sh
for f in webauth_consistency.db webauth_consistency.db-wal webauth_consistency.db-shm; do
  adb exec-out run-as au.com.webauth cat databases/$f > /tmp/$f 2>/dev/null
done
sqlite3 /tmp/webauth_consistency.db
```

Useful queries:

```sql
-- storage authority per vault scope
SELECT vault_id, value FROM sync_metadata WHERE metadata_key = 'storage_authority_state';
-- item count and versions (contents are encrypted)
SELECT vault_id, item_id, version FROM vault_items ORDER BY item_id;
-- deletion floors
SELECT item_id, highest_live_version, highest_deleted_version FROM item_version_records;
-- open deletion journal (should be empty when idle)
SELECT item_id, state, server_version, reason_code FROM deletion_operations;
-- items awaiting a server check
SELECT value FROM sync_metadata WHERE metadata_key = 'reconciliation_required_item_ids';
-- signing journal
SELECT signing_state, delivery_state, document_id IS NOT NULL AS has_result, reason_code FROM signing_operations;
```

Legacy cache presence:

```sh
adb exec-out run-as au.com.webauth cat shared_prefs/webauth_vault_cache.xml | grep -c '"items"'
```

Logs: `adb logcat --pid=$(adb shell pidof au.com.webauth)`.

## Steps

| # | Action | Expected |
|---|---|---|
| 0 | Baseline build. Unlock, wait for sync. | Status `Synced · N items`. DB: authority `SNAPSHOT_VERIFIED`; legacy cache present. |
| 1 | Install the trial build over it (data kept). Unlock, wait for sync. | Status includes `local store upgraded`. DB: authority `ROOM_AUTHORITATIVE`; `vault_items` count = N. |
| 2 | Pull to refresh / sync again. | `Synced · N items`. DB: authority `LEGACY_RETIRED`; legacy cache gone (grep count 0). Same items as the web vault. |
| 3 | Edit an item (change the password), save. | Editor closes; list shows the change after sync. DB: that item's version +1. |
| 4 | Add a new item. | Appears after sync; DB row present. |
| 5 | Delete an item while online. | Disappears. DB: `deletion_operations` empty; `highest_deleted_version` set for it. |
| 6 | Turn airplane mode on (`adb shell cmd connectivity airplane-mode enable`), delete another item. | Status: `Delete sent but not confirmed … stays hidden until the next sync`. Item hidden. DB: one row `SUBMITTED`. |
| 7 | Airplane mode off, sync. | The request never reached the server, so the item **reappears**. DB: journal empty. Then delete it again: gone. |
| 8 | Force-stop during a sync (`adb shell am force-stop au.com.webauth`), relaunch, unlock. | No crash; sync completes; counts correct. |
| 9 | (a) With the vault unlocked, turn airplane mode on, go Home then back to Vault. (b) Force-stop, relaunch: try the passphrase; then, if biometric unlock is enrolled, use it. Airplane mode off. | (a) The vault stays open (no unlock screen); list from Room; status `Offline · showing cached items`. (b) Passphrase unlock needs the server **by design** (server-side attempt limits; no offline brute-force copy on the device): `You're offline. Connect to the internet and try again.` Biometric unlock works offline (key held in the Android Keystore): list from Room, `Offline · showing cached items`. |
| 10 | Force-stop, relaunch, edit an item. | No `LegacyStoreRetiredException` crash (writes routed to Room after restart). |
| 11 | Without restarting the app: Security → rotate vault key, then return to the vault. Then go Home and back to Vault again. | The vault opens directly with the new key (no unlock screen, no `Deriving key…` stall). DB: a new `vault_id` with authority `LEGACY_RETIRED` (started directly on Room); old scope's rows gone. If the unlock screen is shown at any point, unlocking must finish or show an error, never stay on `Deriving key…`. (If the app is restarted first, the new key re-migrates through the legacy path instead: also correct, record which happened.) |
| 12 | Documents: sign a PDF. Then sign the same PDF again. | First: `Signed…`; DB `SIGNED` with `has_result` 1, **or** `PROCESSING` with `result_metadata_missing` if the server's sign response lacks id/hash/verify URL. Record which, and the response's field names: this settles the signing response contract. Second: "Already signed" prompt; Cancel leaves nothing new. |
| 13 | Turn airplane mode on just after tapping sign (during upload). | `The signing outcome is unknown … not retried automatically` **stays on screen** (the list refresh no longer replaces it). DB `RECONCILIATION_REQUIRED`. Signing the same PDF again shows "May already be signed". |
| 14 | (Test account only) Security → delete account. | DB: no rows left for that account. |

## Pass criteria

All steps behave as expected, there are no crashes in logcat, and the database
matches the expected state after each step. Any `LegacyStoreRetiredException`,
`IllegalStateException: Room is not authoritative`, or an item count differing
from the web vault is a failure: capture logcat and the three database files.
