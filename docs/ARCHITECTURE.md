# Architecture overview

This repository contains the **Android client** for White Rabbit WebAuth. The vault API, document-authentication service, portal server, production signing key and Play credentials are separate and remain proprietary.

## High-level flow

```mermaid
flowchart LR
    subgraph Phone["Android device (this repository)"]
        UI["Activities & fragments<br/>MainActivity, VaultFragment, DocumentsActivity"]
        Session["VaultSession<br/>in-memory keys + generation counter"]
        Crypto["VaultCrypto / BiometricVault<br/>AES-256-GCM, Argon2id, Keystore"]
        Cache["VaultCache<br/>device-bound encrypted cache"]
        DeviceSigner["DeviceSigner<br/>Android Keystore EC P-256"]
        Api["VaultApi<br/>HTTPS + signed requests + bounded reads"]
        Fcm["FcmService<br/>wake-up only"]
    end

    subgraph Server["White Rabbit services (closed source)"]
        VaultApiSrv["Vault API<br/>auth, sync, devices"]
        DocsSrv["Document authentication<br/>sign, verify, shares"]
        Portal["WebAuth portal"]
    end

    UI --> Session
    UI --> Api
    UI --> Crypto
    UI --> Cache
    Crypto --> Cache
    Session --> Api
    Api --> DeviceSigner
    Api --> VaultApiSrv
    Api --> DocsSrv
    Fcm -->|"request id only"| Api
    UI -.->|"external browser"| Portal
```

## Main components

| Area | Files | Responsibility |
|---|---|---|
| App shell | `MainActivity`, `ui/*Fragment`, `ui/UiKit` | Five-tab shell (Home, Vault, Devices, Services, More), lock timeout and navigation. |
| Vault crypto | `VaultCrypto`, `BiometricVault`, `VaultSession`, `RecoveryKitActivity`, `VaultLockPolicy` | Local item encryption, key derivation and wrapping, biometric unlock, recovery kit, in-memory session and lock invalidation. |
| Vault sync and cache | `ui/VaultFragment`, `VaultApi`, `VaultCache`, `VaultCacheWriteGate`, `VaultSyncPolicy`, `VaultCachePolicy` | Encrypted sync, rollback/tombstone checks, legacy migration, serialized encrypted cache writes, corruption surfacing and offline display. |
| Device identity | `DeviceSigner`, `ServiceIdentityStore`, `PairDeviceActivity`, `ApproveSignInActivity` | Per-device Android Keystore P-256 signing, 8-character link codes and sign-in approval. |
| Documents | `DocumentsActivity`, `DocumentFileStore`, `MultipartBody`, `SelfieCaptureActivity`, `ShareQr`, `BoundedIo`, `VaultApi` | Document upload/sign flow, signing photo, verification, photo comparison, QR/email sharing, bounded file handling and streaming multipart uploads. |
| Push | `FcmService` | Firebase Cloud Messaging wake-up only; the data message carries a request id and the app fetches metadata over the authenticated API. |

## Key boundaries

- The client never contains the production signing key, Play credentials or server source.
- Server-side code is authoritative for authentication, authorisation, ownership checks, rate limits and document policies.
- Vault plaintext and the master passphrase stay on the device; only ciphertext and wrapped key material are sent to the vault API.
- Document and photograph uploads are streamed through bounded helpers (`BoundedIo`) to avoid unbounded memory reads.
- Optional Firebase push configuration (`google-services.json`) is not committed; when absent, push stays disabled and the app still builds and runs.

See the public [security page](https://webauth.com.au/security.html) and [white papers](https://webauth.com.au/white-papers/) for the full design, key hierarchy and limits.
