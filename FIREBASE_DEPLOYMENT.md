# SentinelX v2 — Firebase Deployment Guide

> **Status:** Local configuration files (`firebase.json`, `firestore.rules`, `firestore.indexes.json`, `backend/functions/`) are complete and unit-tested locally. They have **NOT** been deployed to live Firebase (`sentinelx-mdm`) from this build environment.

## 1. Prerequisites

- Firebase CLI installed (`npm i -g firebase-tools`) and authenticated (`firebase login`).
- Node.js 22+ installed.
- Blaze (pay-as-you-go) plan enabled on the Firebase project (required for Cloud Functions v2).
- OpenSSL installed to generate the ECDSA P-256 command-signing key pair.

## 2. Generate ECDSA P-256 Key Pair

```bash
# Private key (keep strictly in Secret Manager — NEVER commit)
openssl ecparam -name prime256v1 -genkey -noout -out private_p256.pem
openssl pkcs8 -topk8 -nocrypt -in private_p256.pem -out command_signing_private.pem

# Public key (SPKI format distributed to managed devices on enrollment)
openssl ec -in private_p256.pem -pubout -out command_verify_public.spki.pem
```

## 3. Configure Firebase Secrets

```bash
firebase functions:secrets:set COMMAND_SIGNING_PRIVATE_KEY_PEM < command_signing_private.pem
firebase functions:secrets:set COMMAND_VERIFY_PUBLIC_KEY_SPKI < command_verify_public.spki.pem
firebase functions:secrets:set ADMIN_BOOTSTRAP_SECRET
```

Remove the local `.pem` files after uploading them to Secret Manager.

See `backend/functions/.env.example` for optional `ENFORCE_APP_CHECK=true` configuration once Play Integrity is enabled.

## 4. Install Dependencies & Build Cloud Functions

```bash
cd backend/functions
npm install
npm run build
cd ../..
```

## 5. Run Local Tests & Firestore Rules Tests

```bash
# Pure Node 22 backend protocol & auth tests (already passing 9/9)
node --experimental-strip-types --test backend/functions/test/protocol_and_auth.test.mjs

# Firestore emulator rules test suite (requires Java & Firebase emulators)
firebase emulators:exec --only firestore "node firestore.test.js"
```

## 6. Deploy to Production

```bash
firebase deploy --only firestore:rules,firestore:indexes,functions
```

## 7. Bootstrap Initial `SUPER_ADMIN`

1. Sign in as the intended owner admin account via Firebase Auth.
2. Call `bootstrapAdminRole({ bootstrapSecret: "<ADMIN_BOOTSTRAP_SECRET>" })`.
3. Refresh the client ID token (`getIdToken(true)`) so the `SUPER_ADMIN` custom claim takes effect.
4. Confirm `/systemConfig/bootstrapState` has `claimed: true` (one-time bootstrap cannot be rerun).
