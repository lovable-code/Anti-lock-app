import assert from "node:assert/strict";
import crypto from "node:crypto";
import test from "node:test";
import {
  ALLOWED_TRANSITIONS,
  PROTOCOL_VERSION,
  buildCanonicalSigningPayload,
  canTransitionState,
  containsForbiddenSecretFields,
  deriveDeviceUid,
  generateEnrollmentToken,
  generateNonce,
  sha256Hex,
  signCommandEnvelope,
  verifyCommandEnvelope,
} from "../src/protocol.ts";
import {
  AuthorizationError,
  extractAuthContext,
  requireAdminCommandIssuer,
  requireDeviceOwnerMatch,
  requireEnrollmentAdmin,
  requireSuperAdmin,
  validateTelemetryPayload,
} from "../src/authz.ts";

function createTestKeyPair() {
  return crypto.generateKeyPairSync("ec", {
    namedCurve: "prime256v1",
    publicKeyEncoding: { type: "spki", format: "pem" },
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
  });
}

function makeUnsigned(overrides = {}) {
  const now = Date.now();
  return {
    commandId: "cmd-test-001",
    ownerId: "admin-uid-1",
    deviceId: "dev-pixel-9",
    commandType: "LOCK_DEVICE",
    payloadJson: JSON.stringify({ reason: "Security policy enforcement" }),
    issuedAt: now,
    expiresAt: now + 300_000,
    nonce: generateNonce(),
    protocolVersion: PROTOCOL_VERSION,
    ...overrides,
  };
}

test("ECDSA P-256 valid command envelope signs and verifies", () => {
  const { publicKey, privateKey } = createTestKeyPair();
  const unsigned = makeUnsigned();
  const signed = signCommandEnvelope(unsigned, privateKey);

  assert.equal(signed.status, "AUTHORIZED");
  assert.ok(signed.signature.length > 40);

  const check = verifyCommandEnvelope(signed, "dev-pixel-9", "admin-uid-1", publicKey, unsigned.issuedAt + 1000);
  assert.deepEqual(check, { valid: true });
});

test("Canonical signing payload uses base64url without padding and rejects delimiter injection", () => {
  const unsigned = makeUnsigned({ payloadJson: '{"msg":"a|b|c"}' });
  const canonical = buildCanonicalSigningPayload(unsigned);
  assert.equal(canonical.split("|").length, 10);
  assert.ok(!canonical.split("|")[9].includes("="));

  const { privateKey } = createTestKeyPair();
  assert.throws(() => signCommandEnvelope(makeUnsigned({ deviceId: "dev|evil" }), privateKey));
});

test("Tampered payload, wrong signature, wrong deviceId, and wrong ownerId are rejected", () => {
  const { publicKey, privateKey } = createTestKeyPair();
  const other = createTestKeyPair();
  const unsigned = makeUnsigned();
  const signed = signCommandEnvelope(unsigned, privateKey);

  const tamperedPayload = { ...signed, payloadJson: JSON.stringify({ reason: "tampered" }) };
  assert.equal(
    verifyCommandEnvelope(tamperedPayload, "dev-pixel-9", "admin-uid-1", publicKey).valid,
    false
  );

  const wrongDevice = verifyCommandEnvelope(signed, "dev-other", "admin-uid-1", publicKey);
  assert.equal(wrongDevice.valid, false);
  assert.equal(wrongDevice.terminalState, "REJECTED");

  const wrongOwner = verifyCommandEnvelope(signed, "dev-pixel-9", "admin-other", publicKey);
  assert.equal(wrongOwner.valid, false);
  assert.equal(wrongOwner.terminalState, "REJECTED");

  const wrongKey = verifyCommandEnvelope(signed, "dev-pixel-9", "admin-uid-1", other.publicKey);
  assert.equal(wrongKey.valid, false);
  assert.equal(wrongKey.terminalState, "REJECTED");
});

test("Expired command returns EXPIRED and replayed commandId or nonce returns REJECTED", () => {
  const { publicKey, privateKey } = createTestKeyPair();
  const unsigned = makeUnsigned();
  const signed = signCommandEnvelope(unsigned, privateKey);

  const expired = verifyCommandEnvelope(signed, "dev-pixel-9", "admin-uid-1", publicKey, unsigned.expiresAt + 1);
  assert.equal(expired.valid, false);
  assert.equal(expired.terminalState, "EXPIRED");

  const seenCmds = new Set([signed.commandId]);
  const dupCmd = verifyCommandEnvelope(signed, "dev-pixel-9", "admin-uid-1", publicKey, unsigned.issuedAt, seenCmds);
  assert.equal(dupCmd.valid, false);
  assert.equal(dupCmd.terminalState, "REJECTED");

  const seenNonces = new Set([signed.nonce]);
  const dupNonce = verifyCommandEnvelope(
    signed,
    "dev-pixel-9",
    "admin-uid-1",
    publicKey,
    unsigned.issuedAt,
    new Set(),
    seenNonces
  );
  assert.equal(dupNonce.valid, false);
  assert.equal(dupNonce.terminalState, "REJECTED");
});

test("Supported high-privilege commands sign and verify while unsupported commands and forbidden secret fields are blocked", () => {
  const { publicKey, privateKey } = createTestKeyPair();
  for (const cmd of ["STOP_RING", "WIPE_DEVICE"]) {
    const unsigned = makeUnsigned({ commandType: cmd });
    const signed = signCommandEnvelope(unsigned, privateKey);
    const verified = verifyCommandEnvelope(signed, "dev-pixel-9", "admin-uid-1", publicKey, unsigned.issuedAt + 500);
    assert.deepEqual(verified, { valid: true });
  }
  assert.throws(() => signCommandEnvelope(makeUnsigned({ commandType: "WIPE_ALL_NOW" }), privateKey));
  assert.equal(containsForbiddenSecretFields({ pin: "1234" }), true);
  assert.equal(containsForbiddenSecretFields({ smsSecret: "abc" }), true);
  assert.equal(containsForbiddenSecretFields({ message: "Call IT" }), false);
});

test("Command lifecycle state machine enforces valid progression and terminal immutability", () => {
  assert.equal(canTransitionState("CREATED", "AUTHORIZED"), true);
  assert.equal(canTransitionState("AUTHORIZED", "DELIVERED"), true);
  assert.equal(canTransitionState("DELIVERED", "RECEIVED"), true);
  assert.equal(canTransitionState("RECEIVED", "VERIFYING"), true);
  assert.equal(canTransitionState("VERIFYING", "EXECUTING"), true);
  assert.equal(canTransitionState("EXECUTING", "SUCCEEDED"), true);
  assert.equal(canTransitionState("SUCCEEDED", "EXECUTING"), false);
  assert.equal(canTransitionState("REJECTED", "SUCCEEDED"), false);
  assert.equal(canTransitionState("EXPIRED", "EXECUTING"), false);
  assert.deepEqual(ALLOWED_TRANSITIONS.SUCCEEDED, []);
});

test("Enrollment token generator hashes token securely and never repeats", () => {
  const t1 = generateEnrollmentToken();
  const t2 = generateEnrollmentToken();
  assert.notEqual(t1.plaintext, t2.plaintext);
  assert.notEqual(t1.plaintext, t1.tokenHash);
  assert.equal(sha256Hex(t1.plaintext), t1.tokenHash);
  assert.equal(t1.tokenHash.length, 64);
  assert.ok(deriveDeviceUid("dev-1").startsWith("device_"));
  assert.notEqual(deriveDeviceUid("dev-1"), deriveDeviceUid("dev-2"));
});

test("Authorization blocks unauthenticated, role-less, viewer, cross-tenant, and device escalation requests", () => {
  assert.throws(() => extractAuthContext(null), AuthorizationError);
  assert.throws(() => extractAuthContext({ uid: "u1", token: {} }), AuthorizationError);
  assert.throws(() => extractAuthContext({ uid: "d1", token: { role: "DEVICE" } }), AuthorizationError);

  const viewer = extractAuthContext({ uid: "v1", token: { role: "VIEWER" } });
  assert.throws(() => requireAdminCommandIssuer(viewer, "v1"), AuthorizationError);
  assert.throws(() => requireEnrollmentAdmin(viewer), AuthorizationError);

  const adminA = extractAuthContext({ uid: "adminA", token: { role: "ADMIN" } });
  assert.doesNotThrow(() => requireAdminCommandIssuer(adminA, "adminA"));
  assert.throws(() => requireAdminCommandIssuer(adminA, "adminB"), AuthorizationError);
  assert.throws(() => requireSuperAdmin(adminA), AuthorizationError);

  const superAdmin = extractAuthContext({ uid: "sa", token: { role: "SUPER_ADMIN" } });
  assert.doesNotThrow(() => requireSuperAdmin(superAdmin));
  assert.doesNotThrow(() => requireAdminCommandIssuer(superAdmin, "adminB"));

  const deviceA = extractAuthContext({
    uid: "devUidA",
    token: { role: "DEVICE", ownerId: "adminA", deviceId: "devA" },
  });
  assert.throws(() => requireAdminCommandIssuer(deviceA, "adminA"), AuthorizationError);
  assert.throws(() => requireEnrollmentAdmin(deviceA), AuthorizationError);
  assert.doesNotThrow(() => requireDeviceOwnerMatch(deviceA, "adminA", "devA"));
  assert.throws(() => requireDeviceOwnerMatch(deviceA, "adminA", "devB"), AuthorizationError);
  assert.throws(() => requireDeviceOwnerMatch(deviceA, "adminB", "devA"), AuthorizationError);
});

test("Telemetry validator drops out-of-range or invalid values", () => {
  const sanitized = validateTelemetryPayload({
    batteryPercentage: 150,
    isCharging: true,
    latitude: 95,
    longitude: 36.8,
    storageUsedGb: -10,
    provisioningLevel: "FAKE_LEVEL",
    networkStatus: "Wi-Fi",
  });
  assert.equal("batteryPercentage" in sanitized, false);
  assert.equal("latitude" in sanitized, false);
  assert.equal("storageUsedGb" in sanitized, false);
  assert.equal("provisioningLevel" in sanitized, false);
  assert.equal(sanitized.isCharging, true);
  assert.equal(sanitized.longitude, 36.8);
  assert.equal(sanitized.networkStatus, "Wi-Fi");
});
