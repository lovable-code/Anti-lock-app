/**
 * SentinelX v2 Server-Side Authorization & Role Model
 *
 * Strictly separates Admin console identities from Managed Device identities.
 */

export const ADMIN_ROLES = ["SUPER_ADMIN", "ADMIN", "SUPPORT", "VIEWER"] as const;
export type AdminRole = (typeof ADMIN_ROLES)[number];
export type SentinelRole = AdminRole | "DEVICE";

export interface AuthContext {
  uid: string;
  role: SentinelRole;
  ownerId?: string;
  deviceId?: string;
}

export class AuthorizationError extends Error {
  readonly code: "unauthenticated" | "permission-denied" | "invalid-argument" | "failed-precondition";

  constructor(
    code: "unauthenticated" | "permission-denied" | "invalid-argument" | "failed-precondition",
    message: string
  ) {
    super(message);
    this.code = code;
    this.name = "AuthorizationError";
  }
}

export function extractAuthContext(auth?: { uid: string; token: Record<string, unknown> } | null): AuthContext {
  if (!auth?.uid) {
    throw new AuthorizationError("unauthenticated", "Authentication is required.");
  }
  const roleRaw = auth.token?.role;
  if (typeof roleRaw !== "string") {
    throw new AuthorizationError("permission-denied", "Account has no assigned SentinelX role claim.");
  }
  if (roleRaw === "DEVICE") {
    const ownerId = auth.token.ownerId;
    const deviceId = auth.token.deviceId;
    if (typeof ownerId !== "string" || !ownerId || typeof deviceId !== "string" || !deviceId) {
      throw new AuthorizationError("permission-denied", "DEVICE token missing ownerId or deviceId claims.");
    }
    return { uid: auth.uid, role: "DEVICE", ownerId, deviceId };
  }
  if ((ADMIN_ROLES as readonly string[]).includes(roleRaw)) {
    return { uid: auth.uid, role: roleRaw as AdminRole, ownerId: auth.uid };
  }
  throw new AuthorizationError("permission-denied", `Unrecognized role claim: ${roleRaw}`);
}

export function requireSuperAdmin(ctx: AuthContext): void {
  if (ctx.role !== "SUPER_ADMIN") {
    throw new AuthorizationError("permission-denied", "SUPER_ADMIN role required.");
  }
}

export function requireAdminCommandIssuer(ctx: AuthContext, targetOwnerId: string): void {
  if (ctx.role !== "SUPER_ADMIN" && ctx.role !== "ADMIN") {
    throw new AuthorizationError("permission-denied", "ADMIN or SUPER_ADMIN role required to issue commands.");
  }
  if (ctx.role !== "SUPER_ADMIN" && ctx.uid !== targetOwnerId) {
    throw new AuthorizationError("permission-denied", "Cannot manage devices owned by another administrator.");
  }
}

export function requireEnrollmentAdmin(ctx: AuthContext): void {
  if (ctx.role !== "SUPER_ADMIN" && ctx.role !== "ADMIN") {
    throw new AuthorizationError("permission-denied", "ADMIN or SUPER_ADMIN role required to enroll devices.");
  }
}

export function requireDeviceOwnerMatch(ctx: AuthContext, ownerId: string, deviceId: string): void {
  if (ctx.role !== "DEVICE") {
    throw new AuthorizationError("permission-denied", "Managed device identity required.");
  }
  if (ctx.ownerId !== ownerId || ctx.deviceId !== deviceId) {
    throw new AuthorizationError("permission-denied", "Device token does not match requested device or owner.");
  }
}

export function validateTelemetryPayload(data: Record<string, unknown>): Record<string, unknown> {
  const sanitized: Record<string, unknown> = {};
  if (typeof data.batteryPercentage === "number" && data.batteryPercentage >= 0 && data.batteryPercentage <= 100) {
    sanitized.batteryPercentage = Math.round(data.batteryPercentage);
  }
  if (typeof data.isCharging === "boolean") sanitized.isCharging = data.isCharging;
  if (typeof data.networkStatus === "string" && data.networkStatus.length <= 64) {
    sanitized.networkStatus = data.networkStatus;
  }
  if (typeof data.storageTotalGb === "number" && data.storageTotalGb >= 0) sanitized.storageTotalGb = data.storageTotalGb;
  if (typeof data.storageUsedGb === "number" && data.storageUsedGb >= 0) sanitized.storageUsedGb = data.storageUsedGb;
  if (typeof data.ramTotalGb === "number" && data.ramTotalGb >= 0) sanitized.ramTotalGb = data.ramTotalGb;
  if (typeof data.ramUsedGb === "number" && data.ramUsedGb >= 0) sanitized.ramUsedGb = data.ramUsedGb;
  if (typeof data.latitude === "number" && data.latitude >= -90 && data.latitude <= 90) sanitized.latitude = data.latitude;
  if (typeof data.longitude === "number" && data.longitude >= -180 && data.longitude <= 180) sanitized.longitude = data.longitude;
  if (typeof data.locationAccuracyMeters === "number" && data.locationAccuracyMeters >= 0) {
    sanitized.locationAccuracyMeters = data.locationAccuracyMeters;
  }
  if (typeof data.androidVersion === "string" && data.androidVersion.length <= 32) {
    sanitized.androidVersion = data.androidVersion;
  }
  if (typeof data.securityPatch === "string" && data.securityPatch.length <= 32) {
    sanitized.securityPatch = data.securityPatch;
  }
  if (
    typeof data.provisioningLevel === "string" &&
    ["DEVICE OWNER", "DEVICE ADMIN (LIMITED)", "NOT PROVISIONED"].includes(data.provisioningLevel)
  ) {
    sanitized.provisioningLevel = data.provisioningLevel;
  }
  return sanitized;
}
