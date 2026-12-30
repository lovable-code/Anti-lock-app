import crypto from "node:crypto";

/**
 * SentinelX v2 Cryptographic Command Protocol (Node.js / TypeScript)
 *
 * Byte-for-byte compatible with Android:
 *   com.example.security.CommandProtocol.kt
 *
 * Signature scheme: ECDSA P-256 (prime256v1) with SHA-256, ASN.1 DER encoded, Base64 wrapped.
 */

export const PROTOCOL_VERSION = 2;
export const MAX_FUTURE_CLOCK_SKEW_MS = 300_000; // 5 minutes
export const MAX_COMMAND_TTL_MS = 86_400_000; // 24 hours
export const DEFAULT_COMMAND_TTL_MS = 300_000; // 5 minutes

export const SUPPORTED_COMMAND_TYPES = [
  "LOCK_DEVICE",
  "UNLOCK_DEVICE",
  "LOST_MODE",
  "EXIT_LOST_MODE",
  "RING_DEVICE",
  "STOP_RING",
  "SYNC_DEVICE",
  "UPDATE_POLICY",
  "WIPE_DEVICE",
  "REVOKE_DEVICE",
] as const;

export type CommandType = (typeof SUPPORTED_COMMAND_TYPES)[number];

export const COMMAND_LIFECYCLE_STATES = [
  "CREATED",
  "AUTHORIZED",
  "DELIVERED",
  "RECEIVED",
  "VERIFYING",
  "EXECUTING",
  "SUCCEEDED",
  "FAILED",
  "EXPIRED",
  "REJECTED",
] as const;

export type CommandLifecycleState = (typeof COMMAND_LIFECYCLE_STATES)[number];

export const ALLOWED_TRANSITIONS: Record<CommandLifecycleState, readonly CommandLifecycleState[]> = {
  CREATED: ["AUTHORIZED", "REJECTED", "EXPIRED"],
  AUTHORIZED: ["DELIVERED", "RECEIVED", "EXPIRED", "REJECTED"],
  DELIVERED: ["RECEIVED", "EXPIRED", "REJECTED"],
  RECEIVED: ["VERIFYING", "EXPIRED", "REJECTED"],
  VERIFYING: ["EXECUTING", "EXPIRED", "REJECTED", "FAILED"],
  EXECUTING: ["SUCCEEDED", "FAILED"],
  SUCCEEDED: [],
  FAILED: [],
  EXPIRED: [],
  REJECTED: [],
};

export interface SignedCommandEnvelope {
  commandId: string;
  ownerId: string;
  deviceId: string;
  commandType: CommandType;
  payloadJson: string;
  issuedAt: number;
  expiresAt: number;
  nonce: string;
  protocolVersion: number;
  signature: string;
  status: CommandLifecycleState;
}

export function canTransitionState(from: CommandLifecycleState, to: CommandLifecycleState): boolean {
  if (from === to) return false;
  return ALLOWED_TRANSITIONS[from]?.includes(to) ?? false;
}

export function isValidCommandType(raw: unknown): raw is CommandType {
  return typeof raw === "string" && (SUPPORTED_COMMAND_TYPES as readonly string[]).includes(raw);
}

export function base64UrlEncodeNoPadding(input: string | Buffer): string {
  const buf = typeof input === "string" ? Buffer.from(input, "utf8") : input;
  return buf.toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/**
 * Matches Kotlin CommandCanonicalizer.buildSigningPayload() byte-for-byte:
 * v2|<commandId>|<ownerId>|<deviceId>|<commandType>|<issuedAt>|<expiresAt>|<nonce>|<protocolVersion>|<base64url(payloadJson)>
 */
export function buildCanonicalSigningPayload(envelope: Omit<SignedCommandEnvelope, "signature" | "status">): string {
  const payloadB64Url = base64UrlEncodeNoPadding(envelope.payloadJson);
  return [
    "v2",
    envelope.commandId.trim(),
    envelope.ownerId.trim(),
    envelope.deviceId.trim(),
    envelope.commandType.trim(),
    String(envelope.issuedAt),
    String(envelope.expiresAt),
    envelope.nonce.trim(),
    String(envelope.protocolVersion),
    payloadB64Url,
  ].join("|");
}

function hasForbiddenDelimiter(value: string): boolean {
  return value.includes("|") || value.includes("\n") || value.includes("\r");
}

export function signCommandEnvelope(
  unsigned: Omit<SignedCommandEnvelope, "signature" | "status">,
  privateKeyPem: string
): SignedCommandEnvelope {
  if (unsigned.protocolVersion !== PROTOCOL_VERSION) {
    throw new Error(`Unsupported protocolVersion: ${unsigned.protocolVersion}`);
  }
  if (!isValidCommandType(unsigned.commandType)) {
    throw new Error(`Unsupported commandType: ${unsigned.commandType}`);
  }
  if (
    !unsigned.commandId ||
    !unsigned.ownerId ||
    !unsigned.deviceId ||
    !unsigned.nonce ||
    hasForbiddenDelimiter(unsigned.commandId) ||
    hasForbiddenDelimiter(unsigned.ownerId) ||
    hasForbiddenDelimiter(unsigned.deviceId) ||
    hasForbiddenDelimiter(unsigned.nonce)
  ) {
    throw new Error("Command envelope contains invalid or missing required fields");
  }
  if (unsigned.expiresAt <= unsigned.issuedAt || unsigned.expiresAt - unsigned.issuedAt > MAX_COMMAND_TTL_MS) {
    throw new Error("Invalid command timestamp bounds");
  }
  // Ensure payloadJson is valid JSON before signing
  JSON.parse(unsigned.payloadJson || "{}");

  const canonical = buildCanonicalSigningPayload(unsigned);
  const signatureDer = crypto.sign("sha256", Buffer.from(canonical, "utf8"), {
    key: privateKeyPem,
    dsaEncoding: "der",
  });

  return {
    ...unsigned,
    signature: signatureDer.toString("base64"),
    status: "AUTHORIZED",
  };
}

export function verifyCommandEnvelope(
  envelope: SignedCommandEnvelope,
  expectedDeviceId: string,
  expectedOwnerId: string,
  publicKeySpkiPemOrBase64: string,
  nowMs: number = Date.now(),
  seenCommandIds: ReadonlySet<string> = new Set(),
  seenNonces: ReadonlySet<string> = new Set()
): { valid: true } | { valid: false; terminalState: "REJECTED" | "EXPIRED"; reason: string } {
  if (envelope.protocolVersion !== PROTOCOL_VERSION) {
    return { valid: false, terminalState: "REJECTED", reason: "Unsupported protocolVersion" };
  }
  if (!isValidCommandType(envelope.commandType)) {
    return { valid: false, terminalState: "REJECTED", reason: "Unsupported commandType" };
  }
  if (!envelope.commandId || !envelope.ownerId || !envelope.deviceId || !envelope.nonce || !envelope.signature) {
    return { valid: false, terminalState: "REJECTED", reason: "Missing mandatory fields" };
  }
  if (
    hasForbiddenDelimiter(envelope.commandId) ||
    hasForbiddenDelimiter(envelope.ownerId) ||
    hasForbiddenDelimiter(envelope.deviceId) ||
    hasForbiddenDelimiter(envelope.nonce)
  ) {
    return { valid: false, terminalState: "REJECTED", reason: "Forbidden delimiter in envelope fields" };
  }
  if (envelope.deviceId !== expectedDeviceId) {
    return { valid: false, terminalState: "REJECTED", reason: "Target deviceId mismatch" };
  }
  if (envelope.ownerId !== expectedOwnerId) {
    return { valid: false, terminalState: "REJECTED", reason: "OwnerId mismatch" };
  }
  if (envelope.issuedAt <= 0 || envelope.expiresAt <= envelope.issuedAt) {
    return { valid: false, terminalState: "REJECTED", reason: "Invalid timestamp range" };
  }
  if (envelope.expiresAt - envelope.issuedAt > MAX_COMMAND_TTL_MS) {
    return { valid: false, terminalState: "REJECTED", reason: "TTL exceeds max allowed window" };
  }
  if (envelope.issuedAt > nowMs + MAX_FUTURE_CLOCK_SKEW_MS) {
    return { valid: false, terminalState: "REJECTED", reason: "issuedAt too far in future" };
  }
  if (nowMs > envelope.expiresAt) {
    return { valid: false, terminalState: "EXPIRED", reason: "Command expired" };
  }
  if (seenCommandIds.has(envelope.commandId)) {
    return { valid: false, terminalState: "REJECTED", reason: "Duplicate commandId (replay)" };
  }
  if (seenNonces.has(envelope.nonce)) {
    return { valid: false, terminalState: "REJECTED", reason: "Duplicate nonce (replay)" };
  }

  try {
    JSON.parse(envelope.payloadJson || "{}");
  } catch {
    return { valid: false, terminalState: "REJECTED", reason: "Malformed JSON payload" };
  }

  try {
    const pem = publicKeySpkiPemOrBase64.includes("BEGIN PUBLIC KEY")
      ? publicKeySpkiPemOrBase64
      : `-----BEGIN PUBLIC KEY-----\n${publicKeySpkiPemOrBase64.trim()}\n-----END PUBLIC KEY-----`;
    const canonical = buildCanonicalSigningPayload(envelope);
    const sigBuf = Buffer.from(envelope.signature, "base64");
    const ok = crypto.verify("sha256", Buffer.from(canonical, "utf8"), { key: pem, dsaEncoding: "der" }, sigBuf);
    if (!ok) {
      return { valid: false, terminalState: "REJECTED", reason: "Invalid ECDSA signature" };
    }
    return { valid: true };
  } catch {
    return { valid: false, terminalState: "REJECTED", reason: "Signature verification error" };
  }
}

export function sha256Hex(value: string): string {
  return crypto.createHash("sha256").update(value, "utf8").digest("hex");
}

export function generateEnrollmentToken(): { plaintext: string; tokenHash: string } {
  // 24 bytes -> 32 char base64url CSPRNG token (192 bits entropy)
  const plaintext = crypto.randomBytes(24).toString("base64url");
  return { plaintext, tokenHash: sha256Hex(plaintext) };
}

export function generateNonce(): string {
  return crypto.randomBytes(16).toString("hex");
}

export function deriveDeviceUid(deviceId: string): string {
  return `device_${sha256Hex(deviceId).slice(0, 24)}`;
}

export function containsForbiddenSecretFields(payload: Record<string, unknown>): boolean {
  const forbidden = new Set(["pin", "password", "smsSecret", "privateKey", "recoveryToken"]);
  return Object.keys(payload).some((key) => forbidden.has(key));
}
