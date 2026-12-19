# Changelog

All notable changes to the White Rabbit WebAuth Android client are recorded here.

## 1.13.2 (63) — reliability update (prepared 2026-12-19)

Source version 1.13.2 (63) is prepared for the next Google Play release. Google Play production remains 1.13.1 (62) until the 1.13.2 rollout completes.

### Fixed

- **Document and photograph I/O off the UI thread:** uploads are streamed to a private cache file on `Dispatchers.IO` with a 30 MB limit; signing and comparison photos use bounded reads (10 MB); download file writes and stale-file cleanup run on `Dispatchers.IO`.
- **Bounded network reads:** `VaultApi` streams JSON responses with a 4 MB cap and raw document responses with a 50 MB cap.
- **Deletion cache consistency:** a confirmed vault-entry deletion now updates the encrypted local cache immediately and cancels any in-flight sync, so an offline or failed refresh cannot resurrect the entry from a stale cache.
- **Push registration deduplication:** removed the duplicate `onCreate` registration, persisted the last successfully registered FCM token per device, and suppressed concurrent duplicate registration; failures retry on the next resume.
- **Pending document signing and QR scanning state:** staged upload metadata and file path, pending authentication/selfie stage, camera-permission action, QR scan mode, last document id and selected tab are saved and restored across activity recreation. An interrupted biometric confirmation is resumed on resume.
- **Vault cache processing off the main thread:** cache load, save, legacy migration and bad-row fallback reads run on `Dispatchers.IO` with vault-session generation checks.

### Added

- `BoundedIo` stream helpers and 14 new JVM unit tests (53 total): bounded stream/file limits, deletion cache policy and push-token deduplication.
- GitHub Actions workflow for unit tests and a debug build.
- Architecture overview, threat-model summary and release-provenance documentation; Dependabot configuration.

## 1.13.1 (62) — initial public release (2026-12-19)

- Initial public MIT source release of the native Android client: encrypted vault, paired-device management, sign-in approval, document authentication, QR sharing and service status.
- Published at <https://webauth.com.au/source/> and <https://github.com/smillie79/webauth-android>.
