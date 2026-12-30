# SentinelX v2 — Security Model

## 1. Threat Model & Trust Boundaries

| Boundary | Trusted | Untrusted | Enforcement Mechanism |
|---|---|---|---|
| Admin Console -> Backend | Authenticated Admin with Custom Claim (`SUPER_ADMIN`/`ADMIN`) | Client-supplied roles, raw Firestore writes | `authz.ts` + Firebase Auth Custom Claims + `firestore.rules` |
| Backend -> Managed Device | ECDSA P-256 signed envelopes from Cloud Functions | FCM notification payloads, unsigned Firestore docs, replayed packets | `CommandSignatureVerifier` + trusted SPKI public key in `SecureCredentialStore` |
| Managed Device -> Local Storage | Android Keystore (`AES256_SIV` / `AES256_GCM`) | Plaintext `SharedPreferences`, Room DB backups | Fail-closed `SecureStorageUnavailableException`, `android:allowBackup="false"` |
| Offline SMS Channel | Sender in allowlist + HMAC-SHA256 + monotonic counter + v2 expiry | Spoofed SMS, replayed historical SMS, expired SMS | `SmsCommandManager` + `MessageDigest.isEqual` + synchronous `commit()` |
| Local Unlock Keypad | Salted PBKDF2-HMAC-SHA256 PIN or CSPRNG recovery token | Hardcoded defaults, `ANDROID_ID`-derived tokens | `SecureCredentialStore` (120,000 PBKDF2 iterations) |

## 2. Role Hierarchy (Server-Controlled Custom Claims)

- `SUPER_ADMIN`: Manage roles (`setUserRole`), enrollment, issue commands, revoke devices, read tenant data.
- `ADMIN`: Enrollment, issue commands, revoke devices, read tenant data.
- `SUPPORT`: Read-only admin console access.
- `VIEWER`: Read-only admin console access.
- `DEVICE`: Bound strictly to `{ ownerId, deviceId }`; can read its own doc & commands, update bounded telemetry fields and command lifecycle acks only.
- `UNAUTHENTICATED`: Fail-closed default whenever claims are missing, expired, or malformed.

## 3. Cryptographic Controls

- **Remote Command Signing:** ECDSA P-256 (`SHA256withECDSA`, ASN.1 DER, Base64). Private key resides exclusively in backend Secret Manager (`COMMAND_SIGNING_PRIVATE_KEY_PEM`). Managed devices hold only the public verification key (`SPKI`).
- **Canonical Payload:** `v2|<commandId>|<ownerId>|<deviceId>|<commandType>|<issuedAt>|<expiresAt>|<nonce>|<protocolVersion>|<base64urlNoPadding(payloadJson)>`. Delimiter characters (`|`, `\n`, `\r`) are rejected inside all header segments.
- **Replay Protection:** Synchronous persistence of both `commandId` and `nonce` (bounded LRU 200 entries each) before executing side effects.
- **PIN & Recovery Tokens:** PBKDF2-HMAC-SHA256 (`120,000` iterations, 16-byte random hex salt, 256-bit output). Recovery tokens are 12-character CSPRNG strings from an unambiguous 32-char alphabet — never derived from `ANDROID_ID` or hardware serials.
- **SMS Offline Authentication:** `SX2 <LOCK|UNLOCK> <counter> <expiresAtEpochSec> <hmac>` using 256-bit shared secret stored solely in `SecureCredentialStore`, verified with constant-time `MessageDigest.isEqual`.
- **Forbidden Secrets Guard:** Both `firestore.rules` and `backend/functions/src/protocol.ts` block `smsSecret`, `pin`, `password`, `privateKey`, and `recoveryToken` in cloud documents and command payloads.

## 4. Fail-Closed Guarantees

1. If Android Keystore / `EncryptedSharedPreferences` fails to initialize, `SecureCredentialStore` throws `SecureStorageUnavailableException` — zero silent fallback to plaintext prefs.
2. If the policy state cannot be read from encrypted storage, `PolicyEnforcementManager.getCurrentPolicyState()` fails safe to `LOCKED`.
3. If replay state cannot be read, `isCommandProcessed()` fails closed (`true`).
4. If the trusted ECDSA verification key is missing or malformed, `CommandSignatureVerifier` returns `REJECTED`.
5. If a device's Firebase Auth claims lack `role`, `deviceId`, or `ownerId`, `RoleSessionManager` returns `UNAUTHENTICATED`.

## 5. Remaining Security Hardening Items

- Deploy `firestore.rules` and Cloud Functions to the live Firebase project.
- Provision real `COMMAND_SIGNING_PRIVATE_KEY_PEM`, `COMMAND_VERIFY_PUBLIC_KEY_SPKI`, and `ADMIN_BOOTSTRAP_SECRET` via Firebase Secret Manager.
- Replace the mock Google Maps key in `app/src/main/res/values/strings.xml` and `.env.example` with a restricted Maps key from Secrets.
- Enable Firebase App Check (`ENFORCE_APP_CHECK=true`) once Play Integrity attestation is registered for the release SHA-256.
- Add Android-side authenticated HTTPS callable invocation (`FirebaseFunctions` SDK or authenticated HTTP client) so the Admin UI triggers `createEnrollmentToken`, `issueCommand`, and `revokeDevice` directly.
