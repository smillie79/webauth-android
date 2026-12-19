# Threat model summary

This is a public summary for the Android client source. It is not a certification or an independent audit, and it does not replace the design papers or a commissioned review. The server is closed source and outside this repository.

## Assets to protect

- Vault item plaintext and the master passphrase.
- The decrypted vault key and derived keys while the vault is unlocked.
- Device signing identity (Android Keystore EC P-256).
- Document plaintext, signing-photo evidence and share tokens handled by the client.
- Account, device and document metadata.

## Trust boundaries

1. **Device to White Rabbit server:** TLS plus device-signed requests. The device key is non-exportable; the server validates device identity, session epoch, authorisation and rate limits.
2. **App storage:** vault items are stored encrypted in `VaultCache`; the cache uses Keystore-held keys plus a vault-key-derived inner layer (v2). `VaultPrefs` stores non-secret settings and sync high-water markers.
3. **External apps:** document open/share uses scoped `FileProvider` URIs and read grants; camera and photo picking return through scoped Android intents.
4. **Push channel:** FCM is treated as an untrusted wake-up signal. The data message carries only a request id; request metadata is fetched over the authenticated API.

## Principal threats and mitigations

| Threat | Client-side mitigation |
|---|---|
| Offline brute force of a stolen device cache | Argon2id-derived wrapped vault key; Keystore-held outer key; v2 inner cache layer; no weak legacy-only cache fallback. |
| Stale or rolled-back vault data | Version high-water markers, encrypted tombstone verification and generation checks; confirmed deletes update the encrypted cache immediately, invalidate stale writers and serialise cache writes through `VaultCacheWriteGate`. Unreadable cache entries raise `VaultCacheException` rather than masquerading as an empty vault. |
| Locked session used by pending async work | `VaultSession.generation` invalidates pending operations after lock; keys are zeroed and listeners navigate away. |
| Malicious/oversized content providers or server responses | Bounded streaming reads (`BoundedIo`): 30 MB document upload, 10 MB photo, 4 MB JSON, 50 MB raw download; uploads build multipart bodies in temp files (`MultipartBody`) and downloads stream to files, so large payloads are not held in byte arrays. All document/photo file I/O runs off the UI thread. |
| Path traversal through server-supplied names | Downloaded file names are built only from sanitised document ids/tokens and checked against the canonical cache directory. |
| Pending signing/QR state loss during recreation | Pending upload metadata/stage, QR mode, last document and camera action are saved in instance state; the device token is never written to saved state; temp upload files are scoped to app cache and cleaned up. Configuration-change recreation is instrumented; process-death restoration remains a known gap. |
| Duplicate or spurious push registration | Token registration is deduplicated by persisted last-successful token and in-flight token guard. |
| Screen/overlay capture on sensitive screens | Secure-screen flag is applied to vault/document activities; sensitive clipboard copies clear automatically. |
| Lost device / lost key | Recovery kit flow; biometric re-enable; account/device revocation and rotation handled by the service. |

## Residual risks and limits

- The master passphrase is handled as a JVM `String` during some flows; zeroisation is best-effort.
- A compromised or rooted device, malicious accessibility service, or compromised OS cannot be fully defended by the app.
- Secure Share is encrypted at rest under a White Rabbit-held key and is not end-to-end encrypted. Identity Share Pro is planned and not currently live.
- Document comparison is OCR evidence only; it is not a forensic authenticity guarantee.
- FCM metadata and Google Play services are third-party dependencies.
- The cryptographic implementation has not been independently audited; the public assurance page records current verification status.
- This client source is only one part of the system. Server compromise, configuration errors and operational controls are outside this repository.

## Reporting

Report vulnerabilities privately to **admin@webauth.com.au** or via the [vulnerability disclosure policy](https://webauth.com.au/security/vdp.html). Do not open public issues for security reports.
