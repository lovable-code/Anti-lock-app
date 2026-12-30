# SentinelX v2 — Enrollment and Provisioning

## 1. Android Enterprise Single-Device-Owner Constraint

Android allows strictly **one Device Owner** per device. Two separate DPC/MDM apps (such as SentinelX and a third-party launcher MDM) cannot simultaneously hold Device Owner privileges on the same phone. SentinelX distinguishes three truthful provisioning levels:

- `DEVICE OWNER`: Full DPC control (`setLockTaskPackages`, `setLockTaskFeatures`, anti-tamper user restrictions, silent permission grants, uninstall block).
- `DEVICE ADMIN (LIMITED)`: Active legacy Device Admin (`lockNow`, camera disable, wipe when authorized). No Lock Task Mode control or uninstall block.
- `NOT PROVISIONED`: Unprivileged app mode; remote lock enforcement falls back to UI/overlay only.

## 2. Device Owner Provisioning (Lab / Development)

Requires a **factory-reset device with no Google/user accounts added yet**:

```bash
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell dpm set-device-owner com.aistudio.sentinelx.vmdqpy/com.example.receiver.SentinelDeviceAdminReceiver
```

## 3. Production Provisioning Options

- **QR Code Provisioning (Setup Wizard):** 6-tap the Android Welcome screen on a factory-reset device to scan an Android Enterprise provisioning payload pointing to the signed release APK URL, `PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME` (`com.aistudio.sentinelx.vmdqpy/com.example.receiver.SentinelDeviceAdminReceiver`), and SHA-256 package checksum.
- **Zero-Touch / NFC:** Supported via `ProvisioningComplianceActivity` handling `GET_PROVISIONING_MODE` and `ADMIN_POLICY_COMPLIANCE`.

## 4. Identity Enrollment (Independent Device Custom Token)

1. Admin calls `createEnrollmentToken` Cloud Function (requires `SUPER_ADMIN` or `ADMIN` claim).
2. Backend stores only `SHA-256(token)` in `/enrollmentTokens/{tokenHash}` with expiration (`60s`–`1h`).
3. Managed device calls `redeemEnrollmentToken` with the one-time token and its hardware metadata.
4. Backend atomically marks the token used, creates `/users/{ownerId}/devices/{deviceId}`, and returns:
   - `customToken` (scoped to `{ role: "DEVICE", ownerId, deviceId }`)
   - `commandVerifyPublicKeySpki` (ECDSA P-256 public key)
5. Device calls `FirebaseAuth.signInWithCustomToken(customToken)` and stores `ownerId`, `deviceId`, and `commandVerifyPublicKeySpki` in `SecureCredentialStore`.

## 5. Offline Fallback Provisioning

- Owner PIN (PBKDF2-HMAC-SHA256) and 12-char CSPRNG recovery token are configured locally in `SecureCredentialStore`.
- SMS shared secret (64 hex chars) and authorized admin phone numbers are provisioned locally out-of-band — **never** stored in Firestore.
