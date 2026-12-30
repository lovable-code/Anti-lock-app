# SentinelX v2 — System Architecture

## 1. Architectural Overview

SentinelX v2 is a single-APK, role-separated Android Enterprise MDM platform (`applicationId = com.aistudio.sentinelx.vmdqpy`, `namespace = com.example`). A single APK is used because Android permits strictly **one Device Owner** per device and keeps existing `google-services.json` compatibility intact. Runtime identity and authorization are strictly separated using server-assigned Firebase Auth Custom Claims:

- **Administrator identities** hold `role` in `SUPER_ADMIN | ADMIN | SUPPORT | VIEWER` (never installed on managed endpoints).
- **Managed Device identities** hold a device-scoped Firebase Custom Token minted by Cloud Functions (`redeemEnrollmentToken`) with `{ role: "DEVICE", ownerId, deviceId }`.

## 2. High-Level Component Layers

- **Android Security & Crypto Layer (`com.example.security`)**
  - `CommandProtocol.kt` — `CommandType`, `CommandLifecycleState`, `SignedCommandEnvelope`, `CommandCanonicalizer`, `CommandSignatureVerifier` (ECDSA P-256 `SHA256withECDSA`).
  - `SecureCredentialStore.kt` — Fail-closed `EncryptedSharedPreferences` backed by Android Keystore (`AES256_SIV` keys, `AES256_GCM` values), PBKDF2-HMAC-SHA256 (120k iterations), CSPRNG recovery tokens, bounded replay protection.
  - `RoleSessionManager.kt` — Parses server-assigned Custom Claims and fails closed to `UNAUTHENTICATED` when claims are absent or incomplete.
- **Android Policy & Device Management Layer (`com.example.util`, `com.example.service`, `com.example.receiver`)**
  - `PolicyEnforcementManager.kt` — Enforces Device Owner / Device Admin policy, executes verified v2 envelopes (`executeVerifiedSignedCommand`), maintains fail-safe state transitions.
  - `SmsCommandManager.kt` — Out-of-band offline fallback (`SX2` v2 with expiry + `SX` v1 compat), constant-time HMAC-SHA256, monotonic counter, optional authorized sender allowlist.
  - `DeviceAgentManager.kt` — Genuine hardware telemetry (`-1`, `-1.0`, `-1f`, `"UNKNOWN"`, `null` when unavailable).
  - `SentinelFirebaseMessagingService.kt` — Zero-trust FCM wake-up listener (`COMMAND_AVAILABLE` pointer only).
  - `SentinelForegroundService.kt` — Single command listener, siren playback (`startAlarmSiren`/`stopAlarmSiren`), boot/tamper monitors, hides `"Pause Monitor"` when locked or Device Owner.
  - `BootReceiver.kt`, `KioskService.kt`, `DeviceAdminHelper.kt`, `SentinelDeviceAdminReceiver.kt`, `ProvisioningComplianceActivity.kt`.
- **Android Data Layer (`com.example.data`)**
  - `SentinelDatabase.kt` (Room v3, `exportSchema = true`, explicit `MIGRATION_2_3`, zero destructive fallback).
  - `SentinelDao.kt`, `Entities.kt`, `SentinelRepository.kt` (single role-scoped Firestore listener).
- **Backend Control Plane (`backend/functions/src/`, Firebase Cloud Functions v2, Node 22 TypeScript)**
  - `protocol.ts` — ECDSA P-256 signing/verification matching Kotlin canonical format byte-for-byte.
  - `authz.ts` — Role, ownership, and telemetry validation guards.
  - `index.ts` — `bootstrapAdminRole`, `setUserRole`, `createEnrollmentToken`, `redeemEnrollmentToken`, `issueCommand`, `acknowledgeCommand`, `reportHeartbeat`, `revokeDevice`.
- **Data Protection (`firestore.rules`, `firestore.indexes.json`)**
  - Default-deny zero-trust rules enforcing role isolation, server-only command creation, immutable server-written audit logs, forbidden secret fields guard, and zero client access to `/enrollmentTokens`.

## 3. Core Architecture Diagrams

### 3.1 Admin Authentication Flow

```mermaid
sequenceDiagram
    participant Admin as Admin App (Phone A)
    participant Auth as Firebase Auth
    participant CF as Cloud Functions (bootstrapAdminRole / setUserRole)
    participant RSM as RoleSessionManager

    Admin->>Auth: signInWithEmailAndPassword
    Auth-->>Admin: Firebase ID Token
    Admin->>RSM: fetchCurrentSessionClaims()
    alt First-time setup
        Admin->>CF: bootstrapAdminRole(bootstrapSecret)
        CF->>Auth: setCustomUserClaims(uid, { role: "SUPER_ADMIN" })
        Admin->>Auth: getIdToken(forceRefresh = true)
    end
    RSM-->>Admin: VerifiedSessionClaims(role = SUPER_ADMIN/ADMIN/SUPPORT/VIEWER)
```

### 3.2 Managed Device Authentication Flow

```mermaid
sequenceDiagram
    participant Device as Managed Device (Phone B)
    participant CF as redeemEnrollmentToken
    participant Auth as Firebase Auth
    participant Vault as SecureCredentialStore

    Device->>CF: redeemEnrollmentToken(token, deviceId, metadata)
    CF->>Auth: createCustomToken(deviceUid, { role: "DEVICE", ownerId, deviceId })
    CF-->>Device: { customToken, commandVerifyPublicKeySpki }
    Device->>Auth: signInWithCustomToken(customToken)
    Device->>Vault: Store ownerId, deviceId, commandVerifyPublicKeySpki
```

### 3.3 Device Enrollment Flow

```mermaid
sequenceDiagram
    participant Admin as Admin (Phone A)
    participant CF as Cloud Functions
    participant DB as Firestore
    participant Device as Managed Device (Phone B)

    Admin->>CF: createEnrollmentToken(label, ttlMs)
    CF->>DB: Save /enrollmentTokens/{sha256(token)} (used=false)
    CF-->>Admin: One-time plaintext token (QR / manual)
    Admin-->>Device: Deliver token out-of-band
    Device->>CF: redeemEnrollmentToken(token, deviceId, hardwareInfo)
    CF->>DB: Transaction: mark token used=true, create /users/{ownerId}/devices/{deviceId}
    CF-->>Device: Custom token + ECDSA verify public key
```

### 3.4 Remote Command Delivery Flow

```mermaid
sequenceDiagram
    participant Admin as Admin (Phone A)
    participant CF as issueCommand
    participant DB as Firestore
    participant FCM as FCM HTTP v1
    participant Device as Managed Device (Phone B)

    Admin->>CF: issueCommand(ownerId, deviceId, commandType, payload)
    CF->>CF: Authorize role, block forbidden secrets, sign ECDSA P-256
    CF->>DB: Write signed envelope (status=AUTHORIZED)
    CF->>FCM: Send wake-up { type: "COMMAND_AVAILABLE", commandId, deviceId, ownerId }
    FCM-->>Device: Wake-up notification
    Device->>DB: Read signed envelope by commandId
```

### 3.5 Signature Verification Flow

```mermaid
flowchart TD
    A[SignedCommandEnvelope Received] --> B{protocolVersion == 2?}
    B -- No --> R[REJECTED]
    B -- Yes --> C{Required fields & no delimiters?}
    C -- No --> R
    C -- Yes --> D{Exact deviceId & ownerId match?}
    D -- No --> R
    D -- Yes --> E{Within issuedAt/expiresAt window?}
    E -- Expired --> EX[EXPIRED]
    E -- Valid --> F{commandId or nonce replayed?}
    F -- Yes --> R
    F -- No --> G{ECDSA P-256 SPKI signature valid?}
    G -- No --> R
    G -- Yes --> H[Commit replay IDs synchronously]
    H --> I[Execute Policy Action]
```

### 3.6 Policy Execution Flow

```mermaid
flowchart LR
    V[Verified Command] --> P[PolicyEnforcementManager.executeVerifiedSignedCommand]
    P --> LOCK[LOCK_DEVICE / LOST_MODE -> Kiosk + LockTask + DPM]
    P --> UNLOCK[UNLOCK_DEVICE / EXIT_LOST_MODE -> Clear restrictions + stop siren]
    P --> RING[RING_DEVICE -> SentinelForegroundService.startAlarmSiren]
    P --> SYNC[SYNC_DEVICE -> ForegroundService telemetry refresh]
    P --> POL[UPDATE_POLICY -> Camera/Uninstall DPM flags]
    P --> REV[REVOKE_DEVICE -> clearOnRevoke + UNENROLLED]
```

### 3.7 Offline SMS Fallback Flow

```mermaid
flowchart TD
    S[Incoming SMS Multipart Reassembled] --> P{Matches SX2 or SX format?}
    P -- No --> IG[Ignored]
    P -- Yes --> K{Encrypted SMS secret exists?}
    K -- No --> RJ[Rejected]
    K -- Yes --> A{Sender in allowlist if configured?}
    A -- No --> RJ
    A -- Yes --> E{v2 expiresAt valid?}
    E -- Expired --> RJ
    E -- Valid --> C{counter > lastSmsCounter?}
    C -- No --> RJ
    C -- Yes --> M{Constant-time HMAC-SHA256 valid?}
    M -- No --> RJ
    M -- Yes --> CM[Commit counter synchronously]
    CM --> EX[Execute LOCK / UNLOCK]
```

### 3.8 Audit Logging Flow

```mermaid
sequenceDiagram
    participant Actor as Backend / Managed Device
    participant CF as Cloud Functions (Admin SDK)
    participant FS as Firestore (Immutable)
    participant Room as Local Room (audit_logs)

    CF->>FS: Append /users/{ownerId}/auditLogs/{id} & device auditLogs/{id}
    Note over FS: firestore.rules denies all client create/update/delete
    Actor->>Room: Record local operational & diagnostic audit entry
```

## 4. Known Runtime Boundary

Cloud Functions (`backend/functions/`) and updated `firestore.rules` exist as verified source code in this repository. They are **not yet deployed** to the live Firebase project (`sentinelx-mdm`) until the operator provisions secrets and runs `firebase deploy`.
