package com.example.security

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.tasks.await

/**
 * Server-assigned Firebase Custom Claim roles for strict Admin / Managed Device isolation.
 * Managed devices MUST authenticate with a device-scoped custom token (role = DEVICE),
 * never with an administrator's credentials.
 */
enum class SentinelRole {
    SUPER_ADMIN,
    ADMIN,
    SUPPORT,
    VIEWER,
    DEVICE,
    UNAUTHENTICATED;

    val isAdminConsoleRole: Boolean
        get() = this == SUPER_ADMIN || this == ADMIN || this == SUPPORT || this == VIEWER

    val canIssueCommands: Boolean
        get() = this == SUPER_ADMIN || this == ADMIN

    val canManageEnrollment: Boolean
        get() = this == SUPER_ADMIN || this == ADMIN

    val canRevokeDevice: Boolean
        get() = this == SUPER_ADMIN || this == ADMIN

    val canManageRoles: Boolean
        get() = this == SUPER_ADMIN

    val isManagedDevice: Boolean
        get() = this == DEVICE

    companion object {
        fun fromClaim(raw: String?): SentinelRole {
            if (raw.isNullOrBlank()) return UNAUTHENTICATED
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
                ?: UNAUTHENTICATED
        }
    }
}

data class VerifiedSessionClaims(
    val uid: String,
    val role: SentinelRole,
    val deviceId: String? = null,
    val ownerId: String? = null
)

/**
 * Parses and exposes server-issued Firebase Auth Custom Claims.
 * Never grants elevated privileges when claims are missing or unreadable (fail closed).
 */
object RoleSessionManager {
    private const val TAG = "RoleSessionManager"

    fun parseClaims(uid: String?, claims: Map<String, Any>?): VerifiedSessionClaims {
        if (uid.isNullOrBlank()) {
            return VerifiedSessionClaims(uid = "", role = SentinelRole.UNAUTHENTICATED)
        }
        val rawRole = claims?.get("role") as? String
        val role = SentinelRole.fromClaim(rawRole)
        val deviceId = (claims?.get("deviceId") as? String)?.takeIf { it.isNotBlank() }
        val ownerId = (claims?.get("ownerId") as? String)?.takeIf { it.isNotBlank() }
            ?: if (role.isAdminConsoleRole) uid else null

        // Managed device token is invalid without explicit deviceId + ownerId bindings
        if (role == SentinelRole.DEVICE && (deviceId == null || ownerId == null)) {
            Log.w(TAG, "Rejecting DEVICE token missing required deviceId or ownerId claim.")
            return VerifiedSessionClaims(uid = uid, role = SentinelRole.UNAUTHENTICATED)
        }

        return VerifiedSessionClaims(
            uid = uid,
            role = role,
            deviceId = deviceId,
            ownerId = ownerId
        )
    }

    suspend fun fetchCurrentSessionClaims(forceRefresh: Boolean = false): VerifiedSessionClaims {
        val user = try {
            FirebaseAuth.getInstance().currentUser
        } catch (e: Exception) {
            Log.w(TAG, "FirebaseAuth unavailable: ${e.message}")
            null
        } ?: return VerifiedSessionClaims(uid = "", role = SentinelRole.UNAUTHENTICATED)

        return try {
            val tokenResult = user.getIdToken(forceRefresh).await()
            parseClaims(user.uid, tokenResult?.claims)
        } catch (e: Exception) {
            Log.e(TAG, "Failed fetching ID token claims; failing closed", e)
            VerifiedSessionClaims(uid = user.uid, role = SentinelRole.UNAUTHENTICATED)
        }
    }
}
