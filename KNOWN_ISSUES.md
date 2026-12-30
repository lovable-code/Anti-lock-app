# SentinelX v2 — Known Issues and Limitations

## 1. Deployment & Integration Gaps (Expected Pre-Production Items)

1. **Cloud Functions & Firestore Rules Not Deployed:** `backend/functions/` and `firestore.rules` are verified locally but must be deployed by the operator (`firebase deploy`) with real ECDSA P-256 keys in Secret Manager.
2. **No Android Callable SDK Wiring Yet:** `firebase-functions` Android SDK is not currently in `gradle/libs.versions.toml`, so the Admin UI records local `CREATED` command markers and displays deployment instructions rather than calling `issueCommand` / `createEnrollmentToken` / `redeemEnrollmentToken` directly over HTTPS.
3. **Cloud Backup Vault Not Implemented:** `BackupScreen.kt` clearly labels backup as simulated / local timestamp marker only.
4. **Placeholder Google Maps API Key:** `app/src/main/res/values/strings.xml` and `.env.example` still contain `AIzaSyMockKeyForDevEnvironmentEvaluationMapsOnly00`. Replace via AI Studio Secrets before distributing builds with map tiles.
5. **Firebase App Check Enforcement Off by Default:** `ENFORCE_APP_CHECK` defaults to `false` until Play Integrity is configured for the release signing certificate.

## 2. Verification Gaps

6. **Firestore Emulator Test Suite Not Run in Container:** `firestore.test.js` requires Java + Firebase emulator startup; run `firebase emulators:exec --only firestore "node firestore.test.js"` in CI or locally.
7. **No Physical-Device / ADB Verification:** All 38 Android tests run on JVM/Robolectric. Lock Task Mode, Device Owner provisioning, boot persistence, FCM push wake-up, real SMS delivery, and audio siren loudness must be verified on two physical Android devices (see `TESTING_AND_VERIFICATION.md`).
8. **Release Signing Not Verified:** No release keystore env vars are present in this container; only debug APK compilation is verified.

## 3. Non-Blocking Compiler Deprecation Warnings

- `SentinelApplication.kt:109` — `FirebaseMessaging.token` deprecated in newer Java bindings.
- `SentinelFirebaseMessagingService.kt:37-38` — `onNewToken` deprecation notice.
- `DashboardScreen.kt:1435`, `LocationScreen.kt:297` — `rememberMarkerState` deprecation notice.
- `DeviceHardwareFingerprintGenerator.kt:99,102,104` — `Build.SERIAL` deprecated on API 26+.
- `SentinelXApp.kt:110` — Redundant non-null assertion warning (`currentLocalDevice != null`).

## 4. Platform Constraint

- Android permits strictly **one Device Owner** per physical device. Dual-Device-Owner setups (e.g., SentinelX + Headwind MDM simultaneously as Device Owner) are architecturally impossible at the Android OS level.
