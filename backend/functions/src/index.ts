import crypto from "node:crypto";
import { initializeApp } from "firebase-admin/app";
import { getAuth } from "firebase-admin/auth";
import { FieldValue, getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { HttpsError, onCall } from "firebase-functions/v2/https";
import {
  ADMIN_ROLES,
  AuthorizationError,
  extractAuthContext,
  requireAdminCommandIssuer,
  requireDeviceOwnerMatch,
  requireEnrollmentAdmin,
  requireSuperAdmin,
  validateTelemetryPayload,
} from "./authz.js";
import {
  COMMAND_LIFECYCLE_STATES,
  DEFAULT_COMMAND_TTL_MS,
  PROTOCOL_VERSION,
  canTransitionState,
  containsForbiddenSecretFields,
  deriveDeviceUid,
  generateEnrollmentToken,
  generateNonce,
  isValidCommandType,
  sha256Hex,
  signCommandEnvelope,
  type CommandLifecycleState,
} from "./protocol.js";

initializeApp();

const ENFORCE_APP_CHECK = process.env.ENFORCE_APP_CHECK === "true";

function mapError(err: unknown): HttpsError {
  if (err instanceof HttpsError) return err;
  if (err instanceof AuthorizationError) {
    return new HttpsError(err.code, err.message);
  }
  const msg = err instanceof Error ? err.message : "Internal server error";
  return new HttpsError("internal", msg);
}

function getSigningKeys(): { privateKeyPem: string; publicKeySpki: string } {
  const privateKeyPem = process.env.COMMAND_SIGNING_PRIVATE_KEY_PEM?.replace(/\\n/g, "\n");
  const publicKeySpki = process.env.COMMAND_VERIFY_PUBLIC_KEY_SPKI?.replace(/\\n/g, "\n");
  if (!privateKeyPem || !publicKeySpki) {
    throw new HttpsError(
      "failed-precondition",
      "Backend command signing keys are not configured in Secret Manager."
    );
  }
  return { privateKeyPem, publicKeySpki };
}

async function appendImmutableAuditLog(
  ownerId: string,
  deviceId: string | null,
  level: "INFO" | "WARNING" | "CRITICAL",
  event: string,
  actorUid: string,
  actorRole: string,
  details: Record<string, unknown> = {}
): Promise<void> {
  const db = getFirestore();
  const docId = `srv_${Date.now()}_${crypto.randomBytes(6).toString("hex")}`;
  const record = {
    id: docId,
    timestamp: Date.now(),
    serverTimestamp: FieldValue.serverTimestamp(),
    ownerId,
    deviceId: deviceId ?? "system",
    level,
    message: event,
    actorUid,
    actorRole,
    details,
  };
  const batch = db.batch();
  batch.set(db.collection("users").doc(ownerId).collection("auditLogs").doc(docId), record);
  if (deviceId) {
    batch.set(
      db.collection("users").doc(ownerId).collection("devices").doc(deviceId).collection("auditLogs").doc(docId),
      record
    );
  }
  await batch.commit();
}

/**
 * One-time bootstrap to grant the initial SUPER_ADMIN custom claim.
 * Requires ADMIN_BOOTSTRAP_SECRET set in Secret Manager; refuses if already claimed.
 */
export const bootstrapAdminRole = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    if (!req.auth?.uid) {
      throw new HttpsError("unauthenticated", "Sign in before bootstrapping administrator role.");
    }
    const configuredSecret = process.env.ADMIN_BOOTSTRAP_SECRET;
    if (!configuredSecret) {
      throw new HttpsError("failed-precondition", "ADMIN_BOOTSTRAP_SECRET is not configured.");
    }
    const provided = typeof req.data?.bootstrapSecret === "string" ? req.data.bootstrapSecret : "";
    const a = Buffer.from(provided, "utf8");
    const b = Buffer.from(configuredSecret, "utf8");
    if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
      throw new HttpsError("permission-denied", "Invalid bootstrap secret.");
    }

    const db = getFirestore();
    const stateRef = db.collection("systemConfig").doc("bootstrapState");
    await db.runTransaction(async (tx) => {
      const snap = await tx.get(stateRef);
      if (snap.exists && snap.data()?.claimed === true) {
        throw new HttpsError("already-exists", "Initial SUPER_ADMIN has already been bootstrapped.");
      }
      tx.set(stateRef, {
        claimed: true,
        claimedByUid: req.auth!.uid,
        claimedAt: FieldValue.serverTimestamp(),
      });
      tx.set(
        db.collection("users").doc(req.auth!.uid),
        { role: "SUPER_ADMIN", updatedAt: FieldValue.serverTimestamp() },
        { merge: true }
      );
    });

    await getAuth().setCustomUserClaims(req.auth.uid, { role: "SUPER_ADMIN" });
    await appendImmutableAuditLog(
      req.auth.uid,
      null,
      "CRITICAL",
      "Initial SUPER_ADMIN role bootstrapped.",
      req.auth.uid,
      "SUPER_ADMIN"
    );
    return { ok: true, role: "SUPER_ADMIN" };
  } catch (err) {
    throw mapError(err);
  }
});

/**
 * SUPER_ADMIN assigns server-controlled roles (ADMIN, SUPPORT, VIEWER, SUPER_ADMIN).
 */
export const setUserRole = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    const ctx = extractAuthContext(req.auth);
    requireSuperAdmin(ctx);

    const targetUid = typeof req.data?.targetUid === "string" ? req.data.targetUid.trim() : "";
    const role = typeof req.data?.role === "string" ? req.data.role.trim() : "";
    if (!targetUid || !(ADMIN_ROLES as readonly string[]).includes(role)) {
      throw new HttpsError("invalid-argument", "Valid targetUid and admin role are required.");
    }

    await getAuth().setCustomUserClaims(targetUid, { role });
    await getFirestore().collection("users").doc(targetUid).set(
      { role, updatedAt: FieldValue.serverTimestamp(), updatedBy: ctx.uid },
      { merge: true }
    );
    await appendImmutableAuditLog(
      ctx.uid,
      null,
      "WARNING",
      `Assigned role ${role} to user ${targetUid}`,
      ctx.uid,
      ctx.role
    );
    return { ok: true, targetUid, role };
  } catch (err) {
    throw mapError(err);
  }
});

/**
 * Generates a short-lived, one-time enrollment token.
 * Stores ONLY the SHA-256 hash in Firestore (never plaintext token or long-term secrets).
 */
export const createEnrollmentToken = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    const ctx = extractAuthContext(req.auth);
    requireEnrollmentAdmin(ctx);

    const ttlMs = Math.min(Math.max(Number(req.data?.ttlMs) || 600_000, 60_000), 3_600_000);
    const label = typeof req.data?.label === "string" ? req.data.label.trim().slice(0, 64) : "Managed Device";
    const { plaintext, tokenHash } = generateEnrollmentToken();
    const expiresAt = Date.now() + ttlMs;

    await getFirestore().collection("enrollmentTokens").doc(tokenHash).set({
      tokenHash,
      ownerId: ctx.uid,
      label,
      createdAt: FieldValue.serverTimestamp(),
      expiresAt,
      used: false,
    });

    await appendImmutableAuditLog(
      ctx.uid,
      null,
      "INFO",
      `One-time enrollment token generated (label=${label}, expiresAt=${expiresAt}).`,
      ctx.uid,
      ctx.role
    );

    return { enrollmentToken: plaintext, expiresAt, ownerId: ctx.uid };
  } catch (err) {
    throw mapError(err);
  }
});

/**
 * Redeems a one-time enrollment token and mints an independent device-scoped Firebase Custom Token.
 * The managed device NEVER receives administrator credentials.
 */
export const redeemEnrollmentToken = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    const plaintextToken =
      typeof req.data?.enrollmentToken === "string" ? req.data.enrollmentToken.trim() : "";
    const deviceId = typeof req.data?.deviceId === "string" ? req.data.deviceId.trim() : "";
    const model = typeof req.data?.model === "string" ? req.data.model.trim().slice(0, 80) : "UNKNOWN";
    const manufacturer =
      typeof req.data?.manufacturer === "string" ? req.data.manufacturer.trim().slice(0, 80) : "UNKNOWN";
    const androidVersion =
      typeof req.data?.androidVersion === "string" ? req.data.androidVersion.trim().slice(0, 32) : "UNKNOWN";
    const securityPatch =
      typeof req.data?.securityPatch === "string" ? req.data.securityPatch.trim().slice(0, 32) : "UNKNOWN";
    const provisioningLevel =
      typeof req.data?.provisioningLevel === "string" &&
      ["DEVICE OWNER", "DEVICE ADMIN (LIMITED)", "NOT PROVISIONED"].includes(req.data.provisioningLevel)
        ? req.data.provisioningLevel
        : "NOT PROVISIONED";

    if (plaintextToken.length < 16 || !deviceId || deviceId.includes("|") || deviceId.includes("/")) {
      throw new HttpsError("invalid-argument", "Invalid enrollmentToken or deviceId.");
    }

    const { publicKeySpki } = getSigningKeys();
    const tokenHash = sha256Hex(plaintextToken);
    const db = getFirestore();
    const tokenRef = db.collection("enrollmentTokens").doc(tokenHash);
    const deviceUid = deriveDeviceUid(deviceId);

    const ownerId = await db.runTransaction(async (tx) => {
      const snap = await tx.get(tokenRef);
      if (!snap.exists) {
        throw new HttpsError("permission-denied", "Enrollment token not found or invalid.");
      }
      const data = snap.data()!;
      if (data.used === true) {
        throw new HttpsError("failed-precondition", "Enrollment token has already been redeemed.");
      }
      if (typeof data.expiresAt === "number" && Date.now() > data.expiresAt) {
        throw new HttpsError("deadline-exceeded", "Enrollment token has expired.");
      }
      const resolvedOwnerId = data.ownerId as string;
      tx.update(tokenRef, {
        used: true,
        redeemedAt: FieldValue.serverTimestamp(),
        redeemedByDeviceId: deviceId,
      });

      const deviceRef = db.collection("users").doc(resolvedOwnerId).collection("devices").doc(deviceId);
      tx.set(
        deviceRef,
        {
          id: deviceId,
          ownerId: resolvedOwnerId,
          deviceUid,
          name: `${manufacturer} ${model}`.trim() || (data.label as string) || deviceId,
          manufacturer,
          model,
          androidVersion,
          securityPatch,
          provisioningLevel,
          enrollmentState: "ENROLLED",
          isOnline: true,
          lastActiveTime: Date.now(),
          telemetryTimestamp: Date.now(),
          enrolledAt: FieldValue.serverTimestamp(),
        },
        { merge: true }
      );
      return resolvedOwnerId;
    });

    const customToken = await getAuth().createCustomToken(deviceUid, {
      role: "DEVICE",
      ownerId,
      deviceId,
    });

    await appendImmutableAuditLog(
      ownerId,
      deviceId,
      "INFO",
      `Device enrolled with independent custom-token identity (provisioning=${provisioningLevel}).`,
      deviceUid,
      "DEVICE"
    );

    return {
      ok: true,
      ownerId,
      deviceId,
      deviceUid,
      customToken,
      commandVerifyPublicKeySpki: publicKeySpki,
    };
  } catch (err) {
    throw mapError(err);
  }
});

/**
 * Issues a cryptographically signed v2 command envelope and dispatches an FCM wake-up signal.
 * FCM carries ONLY a notification/wake-up pointer (commandId, deviceId) — never executable authority.
 */
export const issueCommand = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    const ctx = extractAuthContext(req.auth);
    const ownerId = typeof req.data?.ownerId === "string" ? req.data.ownerId.trim() : ctx.uid;
    requireAdminCommandIssuer(ctx, ownerId);

    const deviceId = typeof req.data?.deviceId === "string" ? req.data.deviceId.trim() : "";
    const commandType = req.data?.commandType;
    const rawPayload = req.data?.payload && typeof req.data.payload === "object" ? req.data.payload : {};
    const ttlMs = Math.min(Math.max(Number(req.data?.ttlMs) || DEFAULT_COMMAND_TTL_MS, 30_000), 86_400_000);

    if (!deviceId || !isValidCommandType(commandType)) {
      throw new HttpsError("invalid-argument", "Valid deviceId and supported commandType required.");
    }
    if (containsForbiddenSecretFields(rawPayload as Record<string, unknown>)) {
      throw new HttpsError(
        "invalid-argument",
        "Sensitive credentials (PIN, password, smsSecret, privateKey, recoveryToken) are forbidden in command payloads."
      );
    }

    const db = getFirestore();
    const deviceSnap = await db.collection("users").doc(ownerId).collection("devices").doc(deviceId).get();
    if (!deviceSnap.exists) {
      throw new HttpsError("not-found", "Target device is not enrolled under this owner.");
    }
    const deviceData = deviceSnap.data()!;
    if (deviceData.enrollmentState === "REVOKED" && commandType !== "REVOKE_DEVICE") {
      throw new HttpsError("failed-precondition", "Cannot send commands to a revoked device.");
    }

    const { privateKeyPem } = getSigningKeys();
    const commandId = crypto.randomUUID();
    const issuedAt = Date.now();
    const expiresAt = issuedAt + ttlMs;
    const nonce = generateNonce();
    const payloadJson = JSON.stringify(rawPayload);

    const signed = signCommandEnvelope(
      {
        commandId,
        ownerId,
        deviceId,
        commandType,
        payloadJson,
        issuedAt,
        expiresAt,
        nonce,
        protocolVersion: PROTOCOL_VERSION,
      },
      privateKeyPem
    );

    const cmdRef = db
      .collection("users")
      .doc(ownerId)
      .collection("devices")
      .doc(deviceId)
      .collection("commands")
      .doc(commandId);

    await cmdRef.set({
      ...signed,
      senderId: ctx.uid,
      createdAt: FieldValue.serverTimestamp(),
    });

    // Dispatch FCM HTTP v1 wake-up signal (never fail command creation silently; report status truthfully)
    let fcmWakeupStatus: "SENT" | "NO_TOKEN" | "FAILED" = "NO_TOKEN";
    let fcmError: string | null = null;
    const fcmToken = typeof deviceData.fcmToken === "string" ? deviceData.fcmToken.trim() : "";
    if (fcmToken) {
      try {
        await getMessaging().send({
          token: fcmToken,
          android: { priority: "high", ttl: ttlMs },
          data: {
            type: "COMMAND_AVAILABLE",
            commandId,
            deviceId,
            ownerId,
          },
        });
        fcmWakeupStatus = "SENT";
        await cmdRef.update({ status: "DELIVERED", deliveredAt: FieldValue.serverTimestamp() });
      } catch (fcmErr) {
        fcmWakeupStatus = "FAILED";
        fcmError = fcmErr instanceof Error ? fcmErr.message : "FCM delivery failed";
      }
    }

    await appendImmutableAuditLog(
      ownerId,
      deviceId,
      commandType === "REVOKE_DEVICE" || commandType === "LOST_MODE" || commandType === "WIPE_DEVICE"
        ? "CRITICAL"
        : "INFO",
      `Signed command ${commandType} issued (commandId=${commandId}, fcm=${fcmWakeupStatus}).`,
      ctx.uid,
      ctx.role,
      { commandId, commandType, fcmWakeupStatus, fcmError }
    );

    return {
      ok: true,
      commandId,
      status: fcmWakeupStatus === "SENT" ? "DELIVERED" : "AUTHORIZED",
      fcmWakeupStatus,
      fcmError,
      expiresAt,
    };
  } catch (err) {
    throw mapError(err);
  }
});

/**
 * Managed device reports command lifecycle state transitions with server-enforced transition rules.
 */
export const acknowledgeCommand = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    const ctx = extractAuthContext(req.auth);
    const ownerId = typeof req.data?.ownerId === "string" ? req.data.ownerId.trim() : "";
    const deviceId = typeof req.data?.deviceId === "string" ? req.data.deviceId.trim() : "";
    const commandId = typeof req.data?.commandId === "string" ? req.data.commandId.trim() : "";
    const nextStatus = req.data?.status;
    const errorMessage = typeof req.data?.errorMessage === "string" ? req.data.errorMessage.slice(0, 256) : null;

    requireDeviceOwnerMatch(ctx, ownerId, deviceId);
    if (!commandId || !(COMMAND_LIFECYCLE_STATES as readonly string[]).includes(nextStatus)) {
      throw new HttpsError("invalid-argument", "Invalid commandId or lifecycle status.");
    }

    const db = getFirestore();
    const cmdRef = db
      .collection("users")
      .doc(ownerId)
      .collection("devices")
      .doc(deviceId)
      .collection("commands")
      .doc(commandId);

    await db.runTransaction(async (tx) => {
      const snap = await tx.get(cmdRef);
      if (!snap.exists) {
        throw new HttpsError("not-found", "Command document not found.");
      }
      const currentStatus = snap.data()!.status as CommandLifecycleState;
      if (!canTransitionState(currentStatus, nextStatus as CommandLifecycleState)) {
        throw new HttpsError(
          "failed-precondition",
          `Invalid lifecycle transition: ${currentStatus} -> ${nextStatus}`
        );
      }
      tx.update(cmdRef, {
        status: nextStatus,
        executedAt: Date.now(),
        ...(errorMessage ? { errorMessage } : {}),
      });
    });

    await appendImmutableAuditLog(
      ownerId,
      deviceId,
      nextStatus === "REJECTED" || nextStatus === "FAILED" ? "WARNING" : "INFO",
      `Command ${commandId} transitioned to ${nextStatus}.`,
      ctx.uid,
      ctx.role,
      { commandId, status: nextStatus, errorMessage }
    );

    return { ok: true, commandId, status: nextStatus };
  } catch (err) {
    throw mapError(err);
  }
});

/**
 * Managed device reports verified heartbeat telemetry snapshot.
 */
export const reportHeartbeat = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    const ctx = extractAuthContext(req.auth);
    const ownerId = typeof req.data?.ownerId === "string" ? req.data.ownerId.trim() : "";
    const deviceId = typeof req.data?.deviceId === "string" ? req.data.deviceId.trim() : "";
    requireDeviceOwnerMatch(ctx, ownerId, deviceId);

    const sanitized = validateTelemetryPayload(
      req.data?.telemetry && typeof req.data.telemetry === "object" ? req.data.telemetry : {}
    );
    const now = Date.now();
    await getFirestore()
      .collection("users")
      .doc(ownerId)
      .collection("devices")
      .doc(deviceId)
      .set(
        {
          ...sanitized,
          isOnline: true,
          lastActiveTime: now,
          telemetryTimestamp: now,
        },
        { merge: true }
      );
    return { ok: true, serverTime: now };
  } catch (err) {
    throw mapError(err);
  }
});

/**
 * Revokes a managed device's enrollment and invalidates its Firebase refresh tokens.
 */
export const revokeDevice = onCall({ enforceAppCheck: ENFORCE_APP_CHECK }, async (req) => {
  try {
    const ctx = extractAuthContext(req.auth);
    const ownerId = typeof req.data?.ownerId === "string" ? req.data.ownerId.trim() : ctx.uid;
    requireAdminCommandIssuer(ctx, ownerId);

    const deviceId = typeof req.data?.deviceId === "string" ? req.data.deviceId.trim() : "";
    if (!deviceId) {
      throw new HttpsError("invalid-argument", "deviceId is required.");
    }

    const db = getFirestore();
    const deviceRef = db.collection("users").doc(ownerId).collection("devices").doc(deviceId);
    const snap = await deviceRef.get();
    if (!snap.exists) {
      throw new HttpsError("not-found", "Device not found.");
    }
    const deviceUid = (snap.data()?.deviceUid as string | undefined) ?? deriveDeviceUid(deviceId);

    await deviceRef.update({
      enrollmentState: "REVOKED",
      isOnline: false,
      revokedAt: FieldValue.serverTimestamp(),
      revokedBy: ctx.uid,
    });

    try {
      await getAuth().revokeRefreshTokens(deviceUid);
    } catch {
      // Device UID may not exist in Auth if enrollment never completed.
    }

    await appendImmutableAuditLog(
      ownerId,
      deviceId,
      "CRITICAL",
      `Device enrollment revoked by ${ctx.uid}. Refresh tokens invalidated.`,
      ctx.uid,
      ctx.role
    );
    return { ok: true, deviceId, enrollmentState: "REVOKED" };
  } catch (err) {
    throw mapError(err);
  }
});
