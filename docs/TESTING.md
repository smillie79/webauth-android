# Testing and known gaps

This page records what is tested, how it is run, and what is still missing. It is intentionally conservative: a green build is not evidence of production readiness or security assurance.

## How tests run

| Layer | Command | Location |
|---|---|---|
| JVM unit tests | `./gradlew testDebugUnitTest` | `app/src/test/` |
| Android lint | `./gradlew lintDebug` | Android lint report |
| Coverage report | `./gradlew jacocoTestReport` | `app/build/reports/jacoco/jacocoTestReport/` |
| Instrumentation tests | `./gradlew connectedDebugAndroidTest` (requires a device/emulator) | `app/src/androidTest/` |
| Debug build | `./gradlew assembleDebug` | `app/build/outputs/apk/debug/` |

CI runs unit tests, lint, unit coverage and a debug build, plus a second job on an Android 14 (API 34) emulator that runs instrumentation tests and produces a combined coverage report.

## Current baseline (2026-12-19)

- **91 JVM unit tests** pass.
- **45 Android instrumentation tests** pass on an Android 14 API 34 emulator.
- **Measured combined coverage:** 28.8% line, 21.9% branch, 28.3% instruction, 36.5% method (JaCoCo, unit + instrumentation, 1.13.3 development branch). Still below the component coverage floors; no threshold is enforced yet.
- **Lint:** `lintDebug` passes with warnings remaining (the report currently has hundreds of pre-existing warnings; warnings are not yet cleaned up or baselined).
- Signing verification: release APK/AAB signing certificate matches the Play release key (`C69D59C3…51321E`).

High-coverage areas include `BoundedIo` (100% lines), `MultipartBody` (100%), `PushTokenPolicy` (100%), `VaultCachePolicy` (100%), `VaultCacheWriteGate` (93.8%), `VaultCache` (95.7% with instrumentation), and `DocumentFileStore` companion logic (100%). `VaultFragment` and `DocumentsActivity` remain largely uncovered (activity is ~20% lines; fragment ~0%).

## What the tests cover now

- Bounded stream/file reads and oversize rejection.
- Multipart body construction, SHA-256 matching, header sanitisation and temp-file cleanup on failure.
- Cache-write revision gate, stale-writer rejection and delete-writer ordering.
- Vault cache round-trip, corrupt-cache exception instead of empty list, wrong-key rejection (instrumentation, AndroidKeyStore).
- Private file staging, delete scoping and stale cleanup (instrumentation).
- Document file name sanitisation and traversal rejection.
- `DocumentsActivity` recreation, pending upload state restoration and absence of the device token from saved activity state (instrumentation).
- Push token registration deduplication and vault deletion cache policy.
- 1.13.3 foundation: canonical operation payload binding, deletion state machine and Room transactions (intent/confirm/reject/reconcile/quarantine), separate monotonic signing/delivery states including DELIVERY_UNKNOWN, document revision publication guard, AtomicFiles interrupted/concurrent replacement and clock-jump cleanup, mandatory signing selfie policy, transport error classification for oversized success/error responses.
- D-15..D-21 implementation-review fixes: download content validation before atomic move (non-empty/Content-Length/digest/PDF structure), version-aware deletion confirmation, transactional `completeSigning` result persistence, delivery gated on SIGNED, authoritative cancellation rules, single-transaction offline snapshot with unknown-state fail-closed recovery, cancellation propagation.
- File-backed Room recovery suite (`VaultRepositoryFilePersistenceTest`): persist deletion/signing/delivery/publication operations, close DB, reopen from disk and recover outstanding operations.
- D-24..D-27 fixes: generic deletion setter restricted to intermediate states; version-aware rejection restoration and general upsert; PdfRenderer structural validation in managed downloads; immutable delivery/provider IDs and delivery_attempts history/retry; duplicate handler/double-confirmation cleanup.
- Legacy cache → Room migration: deterministic account/vault scope and local item/metadata codecs (JVM); file-backed interrupted-migration rollback with restart and successful retry, item/metadata write failures rolling back completely, idempotent no-op after verification that cannot overwrite verified content, cleanup failure leaving Room authoritative with successful retry (P2-14), cleanup refused before verification, preference metadata/epoch import, conflicting duplicates fail closed, fresh-install and corrupt-cache coordinator paths (P1-12).

## Known gaps (not yet adequate)

- No genuine OS process-death test yet: configuration-change recreation and a file-backed Room close/reopen recovery test are present, but the repository suite uses a live database object/in-memory tests and cannot close the P1 process-death requirement. Test descriptions in `DEFECT_REGISTER.md` are qualified accordingly.
- No memory-pressure / low-RAM / large-file stress test on a constrained device or emulator.
- No end-to-end network interruption, retry, timeout or server-integration tests against a test backend.
- No instrumentation coverage for biometric prompt, camera/selfie capture, QR scanner or the full signing flow.
- `VaultFragment` sync/decrypt/deletion and UI paths are not covered in instrumentation; its migration hook is exercised through the coordinator suite rather than the fragment, and reads/writes still use the legacy encrypted cache. Most of `DocumentsActivity` UI and sharing flows are untested.
- Broad exception handling remains in several legacy components and has not yet had a systematic failure-path audit.
- `DocumentsActivity` remains large (~1,540 lines) and most network/UI flows are not yet wired to `VaultRepository`; backend contract implementation/verification, production wiring of legacy cache cleanup after reads move to Room, and most end-to-end P1 process-death tests remain open.
- Coverage floors from the 1.13.3 specification (repository 90%, deletion journal 95%, atomic files 95%, signing coordinator 90%, error classification 95%, sync controller 90%, DocumentsActivity 60%, VaultFragment 70%, aggregate 35%) are not yet enforced.
- No independent security audit; source publication is not an audit.
- Client-side tests cannot establish server-side enforcement, rate limiting or operational security.

## Interpretation

Use these results as a starting baseline for incremental coverage and failure-path work. Do not treat the green CI run, source publication or signing certificate match as a production-rollout recommendation.
