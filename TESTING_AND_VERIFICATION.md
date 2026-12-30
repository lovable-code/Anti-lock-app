# SentinelX v2 — Testing and Verification

## 1. Automated Verification Executed in This Environment

### 1.1 Android Build & Compilation
- **Command:** `compile_applet` (Gradle debug compilation)
- **Result:** `Build succeeded - the applet is compiled`
- **Artifact:** `app/build/outputs/apk/debug/app-debug.apk` (48M)
- **Room Schema Export:** `app/schemas/com.example.data.SentinelDatabase/3.json` (10,562 bytes)

### 1.2 Android JVM & Robolectric Unit Tests
- **Command:** `./gradlew :app:testDebugUnitTest --rerun-tasks --console=plain`
- **Result:** **38 / 38 PASSED** (0 failures, 0 errors, 0 skipped)

| Test Suite | Tests | Pass | Fail/Err | Skip |
|---|---:|---:|---:|---:|
| `CommandProtocolTest` | 6 | 6 | 0 | 0 |
| `ExampleRobolectricTest` | 1 | 1 | 0 | 0 |
| `ExampleUnitTest` | 1 | 1 | 0 | 0 |
| `GreetingScreenshotTest` | 1 | 1 | 0 | 0 |
| `PolicyEnforcementTest` | 11 | 11 | 0 | 0 |
| `RoleSessionManagerTest` | 3 | 3 | 0 | 0 |
| `SecureCredentialStoreTest` | 5 | 5 | 0 | 0 |
| `SentinelDatabaseMigrationTest` | 1 | 1 | 0 | 0 |
| `SmsCommandTest` | 9 | 9 | 0 | 0 |
| **TOTAL** | **38** | **38** | **0** | **0** |

### 1.3 Backend Node 22 Protocol & Authorization Tests
- **Command:** `node --experimental-strip-types --test backend/functions/test/protocol_and_auth.test.mjs`
- **Result:** **9 / 9 PASSED** (0 failures)

### 1.4 Not Executed in This Environment (Explicitly Marked)
- **Firestore Emulator Rules Test (`firestore.test.js`):** **UNVERIFIED** (emulator runtime deps not installed/started in container).
- **Android Instrumented Tests (`androidTest/`):** **UNVERIFIED** (no emulator or ADB available in cloud build container). Note: `ExampleInstrumentedTest.kt` assertion fixed to `"com.aistudio.sentinelx.vmdqpy"`.
- **Signed Release APK/AAB:** **BLOCKED** (requires production upload keystore credentials).
- **End-to-End Live Firebase & Physical Hardware Tests:** **UNVERIFIED** (Cloud Functions & rules not yet deployed; no physical phones attached).

## 2. Two-Device Physical Verification Test Plan

Prerequisites: Deployed Cloud Functions + `firestore.rules`, ECDSA P-256 secrets configured, Phone A (Admin with `SUPER_ADMIN`/`ADMIN` claim), Phone B (factory-reset test phone provisioned as Device Owner).

| # | Scenario | Expected Result | Status |
|---|---|---|---|
| 1 | Admin login & `bootstrapAdminRole` | Phone A receives `SUPER_ADMIN` claim and sees Admin Console | UNVERIFIED |
| 2 | Create one-time enrollment token | `createEnrollmentToken` stores SHA-256 hash only; returns plaintext once | UNVERIFIED |
| 3 | Redeem token on Phone B | Phone B receives `DEVICE` custom token + SPKI verify key; appears in Phone A fleet | UNVERIFIED |
| 4 | Token replay attempt | Second redemption fails with `failed-precondition` | UNVERIFIED |
| 5 | Cross-device isolation | Phone B cannot read other devices or write `/commands` | UNVERIFIED |
| 6 | Remote `LOCK_DEVICE` via `issueCommand` | FCM wake-up triggers Phone B fetch, ECDSA verify, Lock Task + screen lock, status `SUCCEEDED` | UNVERIFIED |
| 7 | Remote `UNLOCK_DEVICE` via `issueCommand` | Phone B exits Lock Task, stops alarm, clears restrictions, status `SUCCEEDED` | UNVERIFIED |
| 8 | Tampered / unsigned Firestore command | Phone B rejects with `REJECTED` and records warning audit log | UNVERIFIED |
| 9 | Remote `RING_DEVICE` | Phone B plays `ToneGenerator` alarm siren via `SentinelForegroundService` | UNVERIFIED |
| 10 | Reboot persistence while locked | After Phone B reboot, `BootReceiver` reconciles policy and keeps device locked | UNVERIFIED |
| 11 | Offline SMS v2 `LOCK` & `UNLOCK` | Valid sender + valid HMAC + future expiry + incrementing counter executes; replay/expired/wrong sender rejected | UNVERIFIED |
| 12 | Local unlock with PIN & CSPRNG recovery token | PBKDF2 PIN and CSPRNG recovery token unlock Phone B; invalid PIN rejected & alarm after 3 failures | UNVERIFIED |
| 13 | `revokeDevice` | Refresh tokens invalidated, `enrollmentState = REVOKED`, `clearOnRevoke()` wipes secrets on receipt | UNVERIFIED |
