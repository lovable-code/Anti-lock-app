# SentinelX v2 — Migration Report

## 1. Snapshot & Baseline

- Recoverable pre-v2 tarball snapshot: `/tmp/sentinelx_pre_v2_baseline.tar.gz` (37 MB, excluding build caches).
- Baseline unit tests before reconstruction: 21/21 passing.
- Post-reconstruction unit tests: **38/38 passing** (Android JVM/Robolectric) + **9/9 passing** (Backend Node 22).

## 2. Major Architectural Changes

| Area | Before (v1 Prototype) | After (v2 Production-Oriented) |
|---|---|---|
| Identity & Auth | Admin & managed devices shared same Firebase UID | Server-controlled Custom Claims (`SUPER_ADMIN`/`ADMIN`/`SUPPORT`/`VIEWER` vs bound `DEVICE` custom tokens) |
| Command Signing | Unsigned Firestore docs & FCM title/body execution | ECDSA P-256 (`SHA256withECDSA`) signed envelopes created exclusively by backend Cloud Functions |
| FCM Channel | Auto-init disabled; executed arbitrary push strings | Auto-init enabled; token synced; wake-up pointer (`COMMAND_AVAILABLE`) only |
| Secret Storage | Silent plaintext prefs fallback, `ANDROID_ID` recovery token, plaintext `smsSecret` in Firestore, `UPDATE_MASTER_PIN` remote command | Fail-closed `EncryptedSharedPreferences`, PBKDF2-HMAC-SHA256 (120k), 12-char CSPRNG recovery tokens, local-only SMS secret |
| SMS Offline Channel | v1 only, no expiry, no sender allowlist | v2 (`SX2`) with expiry + sender allowlist + constant-time HMAC + synchronous counter (v1 compat preserved) |
| Room Database | v2 with `master_pin` table and destructive fallback | v3, `exportSchema = true`, explicit `MIGRATION_2_3` dropping `master_pin`, normalized command statuses |
| Telemetry & Honesty | Hardcoded fallbacks (`85%`, `128GB`, `8GB`), fake ping (`Random.nextInt(12, 35)`), dummy diagnostics, fake `wss://` & `RSA-2048` labels, simulated backup | Genuine telemetry (`-1`/`-1.0`/`-1f`/`"UNKNOWN"` when unavailable), live diagnostics checks, truthful labels |
| Siren | Referenced methods missing on `SentinelForegroundService` | Implemented `startAlarmSiren` / `stopAlarmSiren` backed by `ToneGenerator` |
| Firestore Rules | Permissive client writes | Zero-trust role-separated rules with immutable audit logs and forbidden secrets guard |
| Backend | None in repo | Firebase Cloud Functions v2 (`backend/functions/src/`) with 8 callable endpoints |

## 3. Data & Compatibility Notes

- Upgrading from Room v2 to v3 automatically runs `SentinelDatabase.MIGRATION_2_3`, dropping `master_pin`, adding v3 columns (`ownerId`, `enrollmentState`, `provisioningLevel`, `telemetryTimestamp`, `issuedAt`, `expiresAt`, `nonce`, `protocolVersion`, `errorMessage`, `executedAt`), and converting legacy `'Pending'`/`'Pending sync'` command statuses to `'CREATED'`.
- Existing devices upgraded from v1 **will not** have a `v2_command_verify_pubkey_spki` or `DEVICE` custom token until re-enrolled via `createEnrollmentToken` / `redeemEnrollmentToken`.
- Existing users must set their local Owner PIN again in the encrypted vault if they previously relied on the dropped `master_pin` Room table.
