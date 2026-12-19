# Changelog

All notable changes to the White Rabbit WebAuth Android client are recorded here.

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
- JaCoCo coverage reporting (`jacocoTestReport`) and `scripts/coverage-summary.py`. Measured baseline on the prepared tree: **11.8% combined line coverage / 10.5% branch coverage** (unit + emulator instrumentation). Coverage is low and is reported as a baseline, not a quality claim.
- `lintDebug` now passes (remaining issues are warnings); Android CI runs unit tests + lint + coverage and a separate API 34 emulator instrumentation job.
- Architecture overview, threat-model summary, testing notes and release-provenance documentation.

## 1.13.1 (62) — initial public release (2026-12-19)

- Initial public MIT source release of the native Android client: encrypted vault, paired-device management, sign-in approval, document authentication, QR sharing and service status.
- Published at <https://webauth.com.au/source/> and <https://github.com/smillie79/webauth-android>.
