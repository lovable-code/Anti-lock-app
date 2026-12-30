# SentinelX v2 — API and Command Protocol

## 1. Signed Remote Command Envelope (Protocol v2)

### 1.1 Supported `commandType` Values

- `LOCK_DEVICE`
- `UNLOCK_DEVICE`
- `LOST_MODE` (optional payload: `{ "message": "...", "contact": "..." }`)
- `EXIT_LOST_MODE`
- `RING_DEVICE`
- `SYNC_DEVICE`
- `UPDATE_POLICY` (optional payload: `{ "cameraDisabled": boolean, "uninstallBlocked": boolean }`)
- `REVOKE_DEVICE`

### 1.2 Canonical Signing Format

Identical byte-for-byte between `backend/functions/src/protocol.ts` and `app/src/main/java/com/example/security/CommandProtocol.kt`:

```text
v2|<commandId>|<ownerId>|<deviceId>|<commandType>|<issuedAt>|<expiresAt>|<nonce>|<protocolVersion>|<base64urlNoPadding(payloadJson)>
```

- Algorithm: ECDSA P-256 (`SHA256withECDSA`, ASN.1 DER, standard Base64 encoded in `signature`).
- Max clock skew: `300,000 ms` (5 minutes).
- Max TTL: `86,400,000 ms` (24 hours).
- Delimiters (`|`, `\n`, `\r`) rejected in header segments.

### 1.3 Lifecycle State Machine

`CREATED` -> `AUTHORIZED` -> `DELIVERED` -> `RECEIVED` -> `VERIFYING` -> `EXECUTING` -> `SUCCEEDED` | `FAILED`  
Early terminal transitions: `EXPIRED`, `REJECTED`. Terminal states (`SUCCEEDED`, `FAILED`, `EXPIRED`, `REJECTED`) are immutable.

## 2. FCM Wake-Up Contract

FCM HTTP v1 messages contain **no executable authority**:

```json
{
  "type": "COMMAND_AVAILABLE",
  "commandId": "<uuid>",
  "deviceId": "<exact-target-device-id>",
  "ownerId": "<owner-uid>"
}
```

`SentinelFirebaseMessagingService` ignores any message missing this exact contract or failing exact `deviceId` match.

## 3. Firebase Cloud Functions v2 (Callable APIs)

| Function | Caller Role | Inputs | Outputs |
|---|---|---|---|
| `bootstrapAdminRole` | Signed-in (one-time) | `{ bootstrapSecret }` | `{ ok, role: "SUPER_ADMIN" }` |
| `setUserRole` | `SUPER_ADMIN` | `{ targetUid, role }` | `{ ok, targetUid, role }` |
| `createEnrollmentToken` | `SUPER_ADMIN` / `ADMIN` | `{ label?, ttlMs? }` | `{ enrollmentToken, expiresAt, ownerId }` |
| `redeemEnrollmentToken` | Unenrolled device | `{ enrollmentToken, deviceId, model, manufacturer, androidVersion, securityPatch, provisioningLevel }` | `{ ok, ownerId, deviceId, deviceUid, customToken, commandVerifyPublicKeySpki }` |
| `issueCommand` | `SUPER_ADMIN` / `ADMIN` (owner) | `{ ownerId?, deviceId, commandType, payload?, ttlMs? }` | `{ ok, commandId, status, fcmWakeupStatus, fcmError, expiresAt }` |
| `acknowledgeCommand` | Bound `DEVICE` | `{ ownerId, deviceId, commandId, status, errorMessage? }` | `{ ok, commandId, status }` |
| `reportHeartbeat` | Bound `DEVICE` | `{ ownerId, deviceId, telemetry }` | `{ ok, serverTime }` |
| `revokeDevice` | `SUPER_ADMIN` / `ADMIN` (owner) | `{ ownerId?, deviceId }` | `{ ok, deviceId, enrollmentState: "REVOKED" }` |

## 4. Offline Out-of-Band SMS Protocol

- **v2 (recommended):** `SX2 <LOCK|UNLOCK> <counter> <expiresAtEpochSec> <hmacSha256Hex>`
  - Signed data: `SX2:<LOCK|UNLOCK>:<counter>:<expiresAtEpochSec>`
- **v1 (legacy compat):** `SX <LOCK|UNLOCK> <counter> <hmacSha256Hex>`
  - Signed data: `<LOCK|UNLOCK>:<counter>`
- Secret: 32 bytes (64 hex chars), stored only in `SecureCredentialStore`.
- Monotonic counter persisted synchronously before execution; optional authorized sender allowlist strips formatting chars while preserving `+` and digits.
