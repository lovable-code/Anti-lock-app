# SentinelX v2 — Database Schema

## 1. Local Room Database (Schema Version 3)

- Database class: `com.example.data.SentinelDatabase`
- Version: `3`, `exportSchema = true`
- Exported schema artifact: `app/schemas/com.example.data.SentinelDatabase/3.json`
- Migration policy: Explicit `MIGRATION_2_3` (no `fallbackToDestructiveMigration`).

### 1.1 `devices`

| Column | Type | Notes |
|---|---|---|
| `id` | TEXT PK | Stable device identifier |
| `name`, `manufacturer`, `model` | TEXT | Hardware display metadata |
| `androidVersion`, `securityPatch` | TEXT | `"UNKNOWN"` when unavailable |
| `batteryPercentage` | INTEGER | `0..100`, `-1` = UNAVAILABLE |
| `isCharging` | INTEGER (Boolean) | Real charging flag |
| `networkStatus` | TEXT | `"Wi-Fi"`, `"Cellular"`, `"Ethernet"`, `"Offline"`, `"UNKNOWN"` |
| `storageTotalGb`, `storageUsedGb` | REAL | `-1.0` = UNAVAILABLE |
| `ramTotalGb`, `ramUsedGb` | REAL | `-1.0` = UNAVAILABLE |
| `isOnline` | INTEGER (Boolean) | Derived from real connectivity/heartbeat |
| `lastActiveTime` | INTEGER | Epoch ms |
| `healthScore` | INTEGER | `0..100`, `-1` = UNAVAILABLE |
| `latitude`, `longitude` | REAL (nullable) | `null` when unavailable |
| `locationAccuracyMeters` | REAL | `-1f` = UNAVAILABLE |
| `isLostMode`, `isLocked`, `isAlarmActive` | INTEGER (Boolean) | Enforcement states |
| `customLostMessage`, `customLostContact` | TEXT | Lost Mode banner fields |
| `ownerId` | TEXT (v3) | Owning tenant UID |
| `enrollmentState` | TEXT (v3) | `UNENROLLED`, `ENROLLED`, `REVOKED` |
| `provisioningLevel` | TEXT (v3) | `DEVICE OWNER`, `DEVICE ADMIN (LIMITED)`, `NOT PROVISIONED` |
| `telemetryTimestamp` | INTEGER (v3) | Last telemetry reading epoch ms |

### 1.2 `audit_logs`

| Column | Type | Notes |
|---|---|---|
| `id` | INTEGER PK AUTOINCREMENT | Local log row ID |
| `timestamp` | INTEGER | Epoch ms |
| `message` | TEXT | Structured log message (zero plaintext secrets) |
| `level` | TEXT | `INFO`, `WARNING`, `CRITICAL` |
| `deviceId` | TEXT | Target device or `"system"` |

### 1.3 `commands`

| Column | Type | Notes |
|---|---|---|
| `commandId` | TEXT PK | UUID command ID |
| `type` | TEXT | Canonical `CommandType` wire name |
| `targetDeviceId` | TEXT | Target device ID |
| `senderId` | TEXT | Issuing admin UID |
| `timestamp` | INTEGER | Issued/recorded epoch ms |
| `payloadJson` | TEXT | JSON string payload |
| `status` | TEXT | `CREATED`, `AUTHORIZED`, `DELIVERED`, `RECEIVED`, `VERIFYING`, `EXECUTING`, `SUCCEEDED`, `FAILED`, `EXPIRED`, `REJECTED` |
| `signature` | TEXT | Base64 ASN.1 DER ECDSA P-256 signature |
| `ownerId` | TEXT (v3) | Owning tenant UID |
| `issuedAt`, `expiresAt` | INTEGER (v3) | Validity window epoch ms |
| `nonce` | TEXT (v3) | Replay-protection nonce |
| `protocolVersion` | INTEGER (v3) | Default `2` |
| `errorMessage` | TEXT (v3) | Rejection/failure reason |
| `executedAt` | INTEGER (v3) | Execution completion epoch ms |

### 1.4 Removed Table (`MIGRATION_2_3`)

- `master_pin` was **dropped** in Room v3. Owner PIN hashes and CSPRNG offline recovery token hashes reside exclusively in Android Keystore-backed `SecureCredentialStore` (`sentinel_secure_vault_v2`).

## 2. Cloud Firestore Schema

| Path | Client Read | Client Write | Purpose |
|---|---|---|---|
| `/users/{ownerId}` | Owner or `SUPER_ADMIN` | Denied (CF only) | Role & tenant metadata |
| `/users/{ownerId}/devices/{deviceId}` | Owner admin or bound `DEVICE` | Create/delete denied; bounded update by `DEVICE` (telemetry) or `ADMIN` (`name`, `notes`, `customLostMessage`, `customLostContact`) | Managed device inventory |
| `/users/{ownerId}/devices/{deviceId}/commands/{commandId}` | Owner admin or bound `DEVICE` | Create/delete denied; `DEVICE` updates `status`, `executedAt`, `errorMessage` only | Signed command envelopes |
| `/users/{ownerId}/devices/{deviceId}/auditLogs/{logId}` | Owner admin or bound `DEVICE` | Denied (CF only) | Immutable per-device audit trail |
| `/users/{ownerId}/auditLogs/{logId}` | Owner admin | Denied (CF only) | Immutable tenant audit trail |
| `/enrollmentTokens/{tokenHash}` | Denied | Denied | SHA-256 hashed one-time enrollment tokens |
| `/systemConfig/publicKeys` | Signed-in users | Denied (CF only) | Command verification public key metadata |

Forbidden fields rejected on writes: `smsSecret`, `pin`, `password`, `privateKey`, `recoveryToken`.
