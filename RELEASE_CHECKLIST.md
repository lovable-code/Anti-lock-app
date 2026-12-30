# SentinelX v2 — Release Checklist

## Security & Secrets
- [x] Zero plaintext PINs or `smsSecret` values read from or written to Firestore.
- [x] Fail-closed `EncryptedSharedPreferences` backed by Android Keystore (`AES256_SIV`/`AES256_GCM`).
- [x] ECDSA P-256 command signing & verification protocol implemented identically in Kotlin and TypeScript.
- [x] CSPRNG 12-char offline recovery tokens (zero `ANDROID_ID` derivation).
- [x] SMS v2 format with expiry + authorized sender allowlist + constant-time HMAC.
- [ ] Generate production ECDSA P-256 keypair and store in Firebase Secret Manager.
- [ ] Set `ADMIN_BOOTSTRAP_SECRET` in Secret Manager and bootstrap initial `SUPER_ADMIN` once.
- [ ] Replace mock `google_maps_key` in `strings.xml` / `.env.example` with a restricted production key from AI Studio Secrets.
- [ ] Configure Play Integrity & enable `ENFORCE_APP_CHECK=true`.

## Backend & Database
- [x] Zero-trust `firestore.rules` written and aligned with backend Cloud Functions.
- [x] `firestore.indexes.json` and `firebase.json` created.
- [x] Backend Node 22 unit tests passing (`9/9`).
- [x] Room v3 schema exported (`app/schemas/com.example.data.SentinelDatabase/3.json`) with tested `MIGRATION_2_3`.
- [ ] Install `backend/functions` deps, build TypeScript (`npm run build`), and run `firebase emulators:exec --only firestore "node firestore.test.js"`.
- [ ] Deploy `firestore.rules`, `firestore.indexes.json`, and Cloud Functions v2 to live Firebase.
- [ ] Add Android HTTPS callable client (`firebase-functions` SDK or authenticated client) for live Admin Console dispatch.

## Build & Testing
- [x] `compile_applet` succeeds (debug APK built: 48M).
- [x] `./gradlew :app:testDebugUnitTest --rerun-tasks` passes (`38/38`).
- [x] `ExampleInstrumentedTest.kt` package assertion fixed to `com.aistudio.sentinelx.vmdqpy`.
- [ ] Complete all 13 physical-device scenarios in `TESTING_AND_VERIFICATION.md` using Phone A (Admin) and Phone B (Device Owner).
- [ ] Generate signed release APK/AAB using production upload keystore.
- [ ] Remove/disable unused permissions if not required for Google Play track compliance.
