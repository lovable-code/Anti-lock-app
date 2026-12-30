package com.example.cloud

import android.content.Context
import android.util.Log
import com.example.data.DeviceEntity
import com.example.security.CommandLifecycleState
import com.example.security.CommandType
import com.example.security.SentinelRole
import com.example.security.VerifiedSessionClaims
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.tasks.await
import java.security.SecureRandom
import java.util.UUID

data class SparkPairingCode(
    val code: String,
    val ownerId: String,
    val expiresAt: Long,
    val qrUri: String
)

data class SparkCommandResult(
    val commandId: String,
    val status: String,
    val expiresAt: Long
)

/**
 * Direct-Firestore transport for Firebase's free Spark plan (no billing card, no Cloud Functions).
 *
 * Security model:
 * - Both admin and managed phones sign into the same Firebase Auth owner account (no custom `role` claim).
 * - `firestore.rules` strictly isolates all reads/writes to `/users/{request.auth.uid}/...`
 *   and blocks forbidden secret fields (`smsSecret`, `pin`, `password`, `privateKey`, `recoveryToken`).
 * - Enterprise Cloud Functions v2 custom-claim accounts (`SUPER_ADMIN`, `ADMIN`, `DEVICE`, etc.)
 *   NEVER use this path.
 */
object SparkDirectFirestoreService {
    private const val TAG = "SparkFirestore"
    private const val PREFS_NAME = "sentinel_prefs"
    const val PREF_SPARK_FREE_MODE = "spark_direct_firestore_enabled"
    private const val COMMAND_TTL_MS = 10L * 60L * 1000L // 10 minutes
    private const val PAIRING_TTL_MS = 15L * 60L * 1000L // 15 minutes
    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val secureRandom = SecureRandom()

    fun isSparkModeEnabled(context: Context): Boolean {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_SPARK_FREE_MODE, true)
        } catch (_: Exception) {
            true
        }
    }

    fun setSparkModeEnabled(context: Context, enabled: Boolean) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_SPARK_FREE_MODE, enabled)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Failed persisting $PREF_SPARK_FREE_MODE: ${e.message}")
        }
    }

    /**
     * Returns true when Spark free mode is enabled AND the user is signed in to Firebase Auth
     * with a standard account (no enterprise custom `role` claim).
     */
    fun isSparkModeActive(context: Context, claims: VerifiedSessionClaims): Boolean {
        return isSparkModeEnabled(context) &&
            claims.uid.isNotBlank() &&
            claims.role == SentinelRole.UNAUTHENTICATED
    }

    internal fun shouldProcessIncomingSparkCommand(
        expectedOwnerId: String,
        expectedDeviceId: String,
        docOwnerId: String,
        docDeviceId: String,
        docStatus: String,
        expiresAt: Long,
        nowMs: Long,
        alreadyProcessed: Boolean
    ): Pair<Boolean, String> {
        if (alreadyProcessed) return false to "Already processed"
        if (docOwnerId != expectedOwnerId) return false to "Owner mismatch"
        if (docDeviceId != expectedDeviceId) return false to "Target device mismatch"
        if (!docStatus.equals("PENDING", ignoreCase = true)) return false to "Not pending ($docStatus)"
        if (expiresAt in 1L..nowMs) return false to "Command expired"
        return true to "OK"
    }

    internal fun buildSafeDeviceMap(ownerId: String, device: DeviceEntity): Map<String, Any?> {
        return hashMapOf<String, Any?>(
            "id" to device.id,
            "ownerId" to ownerId,
            "name" to device.name,
            "manufacturer" to device.manufacturer,
            "model" to device.model,
            "androidVersion" to device.androidVersion,
            "securityPatch" to device.securityPatch,
            "batteryPercentage" to device.batteryPercentage,
            "isCharging" to device.isCharging,
            "networkStatus" to device.networkStatus,
            "storageTotalGb" to device.storageTotalGb,
            "storageUsedGb" to device.storageUsedGb,
            "ramTotalGb" to device.ramTotalGb,
            "ramUsedGb" to device.ramUsedGb,
            "isOnline" to device.isOnline,
            "lastActiveTime" to device.lastActiveTime,
            "telemetryTimestamp" to device.telemetryTimestamp,
            "healthScore" to device.healthScore,
            "latitude" to device.latitude,
            "longitude" to device.longitude,
            "locationAccuracyMeters" to device.locationAccuracyMeters,
            "isLocked" to device.isLocked,
            "isLostMode" to device.isLostMode,
            "isAlarmActive" to device.isAlarmActive,
            "customLostMessage" to device.customLostMessage,
            "customLostContact" to device.customLostContact,
            "enrollmentState" to device.enrollmentState,
            "provisioningLevel" to device.provisioningLevel
        ).filterValues { it != null }
    }

    private fun generatePairingCode(): String {
        return buildString(8) {
            repeat(8) {
                append(CODE_ALPHABET[secureRandom.nextInt(CODE_ALPHABET.length)])
            }
        }
    }

    suspend fun upsertDevice(ownerId: String, device: DeviceEntity): Result<Unit> {
        return try {
            val payload = buildSafeDeviceMap(ownerId, device)
            FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("devices").document(device.id)
                .set(payload, SetOptions.merge())
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Spark upsertDevice failed for ${device.id}: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun createPairingCode(ownerId: String, label: String): Result<SparkPairingCode> {
        return try {
            val now = System.currentTimeMillis()
            val expiresAt = now + PAIRING_TTL_MS
            val code = generatePairingCode()
            val doc = hashMapOf(
                "code" to code,
                "ownerId" to ownerId,
                "label" to label.trim().take(64),
                "createdAt" to now,
                "expiresAt" to expiresAt,
                "used" to false
            )
            FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("pairing").document(code)
                .set(doc)
                .await()
            Result.success(
                SparkPairingCode(
                    code = code,
                    ownerId = ownerId,
                    expiresAt = expiresAt,
                    qrUri = "sentinelx://enroll?mode=spark&ownerId=$ownerId&token=$code"
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Spark createPairingCode failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun redeemPairingCode(
        ownerId: String,
        rawCode: String,
        localDevice: DeviceEntity
    ): Result<String> {
        return try {
            val code = rawCode.trim().uppercase()
            val db = FirebaseFirestore.getInstance()
            val ref = db.collection("users").document(ownerId)
                .collection("pairing").document(code)
            val snap = ref.get().await()
            if (!snap.exists()) {
                return Result.failure(IllegalArgumentException("Pairing code '$code' not found under this account."))
            }
            val used = snap.getBoolean("used") ?: false
            val expiresAt = snap.getLong("expiresAt") ?: 0L
            if (used) {
                return Result.failure(IllegalStateException("Pairing code '$code' has already been used."))
            }
            if (expiresAt > 0L && System.currentTimeMillis() > expiresAt) {
                return Result.failure(IllegalStateException("Pairing code '$code' has expired."))
            }

            upsertDevice(ownerId, localDevice.copy(ownerId = ownerId, enrollmentState = "ENROLLED")).getOrThrow()

            ref.update(
                mapOf(
                    "used" to true,
                    "redeemedAt" to System.currentTimeMillis(),
                    "deviceId" to localDevice.id
                )
            ).await()

            Result.success("Paired '${localDevice.name}' via free Spark Firestore sync.")
        } catch (e: Exception) {
            Log.w(TAG, "Spark redeemPairingCode failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun issueDirectCommand(
        ownerId: String,
        deviceId: String,
        commandType: CommandType,
        payloadJson: String = "{}",
        senderUid: String = ownerId
    ): Result<SparkCommandResult> {
        return try {
            val now = System.currentTimeMillis()
            val expiresAt = now + COMMAND_TTL_MS
            val commandId = "spark-${UUID.randomUUID().toString().take(12)}"
            val safePayload = if (payloadJson.length <= 4096) payloadJson else "{}"

            val doc = hashMapOf<String, Any>(
                "commandId" to commandId,
                "ownerId" to ownerId,
                "deviceId" to deviceId,
                "senderId" to senderUid,
                "commandType" to commandType.name,
                "payloadJson" to safePayload,
                "status" to "PENDING",
                "protocolVersion" to 0,
                "issuedAt" to now,
                "expiresAt" to expiresAt,
                "nonce" to UUID.randomUUID().toString().take(16)
            )
            FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("devices").document(deviceId)
                .collection("commands").document(commandId)
                .set(doc)
                .await()

            Result.success(SparkCommandResult(commandId, "PENDING", expiresAt))
        } catch (e: Exception) {
            Log.w(TAG, "Spark issueDirectCommand failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun acknowledgeDirectCommand(
        ownerId: String,
        deviceId: String,
        commandId: String,
        status: CommandLifecycleState,
        errorMessage: String = ""
    ) {
        try {
            FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("devices").document(deviceId)
                .collection("commands").document(commandId)
                .update(
                    mapOf(
                        "status" to status.name,
                        "executedAt" to System.currentTimeMillis(),
                        "errorMessage" to errorMessage.take(256)
                    )
                )
                .await()
        } catch (e: Exception) {
            Log.w(TAG, "Spark acknowledgeDirectCommand failed for $commandId: ${e.message}")
        }
    }

    suspend fun revokeDevice(ownerId: String, deviceId: String): Result<Unit> {
        return try {
            FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("devices").document(deviceId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Spark revokeDevice failed for $deviceId: ${e.message}")
            Result.failure(e)
        }
    }
}
