package com.example.service

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.example.data.AuditLogEntity
import com.example.data.CommandEntity
import com.example.data.SentinelDatabase
import com.example.security.CommandLifecycleState
import com.example.security.RoleSessionManager
import com.example.security.SecureCredentialStore
import com.example.security.SecureStorageUnavailableException
import com.example.security.SentinelRole
import com.example.security.SignedCommandEnvelope
import com.example.util.PolicyEnforcementManager
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Zero-trust Firebase Cloud Messaging handler for SentinelX v2.
 *
 * Security invariants:
 * - FCM payloads are treated EXCLUSIVELY as untrusted wake-up hints
 *   (`{ type: "COMMAND_AVAILABLE", commandId, deviceId, ownerId }`).
 * - NEVER executes commands directly from FCM `data` fields or `notification.title`/`body`.
 * - Exact `deviceId` and `ownerId` matching only (no substring matching, no "ALL" wildcard).
 * - Fetches the authoritative signed command envelope from Firestore and verifies its
 *   ECDSA P-256 signature via [PolicyEnforcementManager.executeVerifiedSignedCommand].
 */
class SentinelFirebaseMessagingService : FirebaseMessagingService() {

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        if (token.isBlank()) return
        Log.i(TAG, "New FCM token received (len=${token.length}, suffix=...${token.takeLast(6)})")

        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_FCM_TOKEN, token)
            .remove(com.example.SentinelApplication.PREF_FCM_HARD_FAILURE_CODE)
            .remove(com.example.SentinelApplication.PREF_FCM_BACKOFF_UNTIL_MS)
            .apply()

        runBlocking {
            withTimeoutOrNull(8_000L) {
                syncTokenToFirestore(applicationContext, token)
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        Log.i(TAG, "FCM wake-up received from: ${remoteMessage.from}")

        val data = remoteMessage.data
        val msgType = data["type"]?.trim()
        val commandId = data["commandId"]?.trim()
        val targetDeviceId = data["deviceId"]?.trim()
        val targetOwnerId = data["ownerId"]?.trim()

        // Strictly ignore notifications or arbitrary data payloads lacking wake-up contract.
        if (msgType != WAKEUP_TYPE || commandId.isNullOrBlank() || targetDeviceId.isNullOrBlank()) {
            Log.w(TAG, "Ignoring FCM message without valid COMMAND_AVAILABLE wake-up pointer.")
            return
        }

        val localDeviceId = DeviceAgentManager.getLocalDeviceId(applicationContext)
        if (targetDeviceId != localDeviceId) {
            Log.w(TAG, "FCM wake-up target mismatch ($targetDeviceId != $localDeviceId). Ignoring.")
            return
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SentinelX:FCMWakeLock"
        )
        wakeLock?.acquire(15_000L)

        try {
            runBlocking {
                val completed = withTimeoutOrNull(12_000L) {
                    fetchAndVerifySignedCommand(commandId, targetDeviceId, targetOwnerId)
                    true
                }
                if (completed == null) {
                    Log.w(TAG, "Timed out verifying FCM-referenced command $commandId")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling FCM wake-up", e)
        } finally {
            if (wakeLock?.isHeld == true) {
                try {
                    wakeLock.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing FCM WakeLock: ${e.message}")
                }
            }
        }
    }

    private suspend fun fetchAndVerifySignedCommand(
        commandId: String,
        targetDeviceId: String,
        targetOwnerId: String?
    ) {
        val claims = RoleSessionManager.fetchCurrentSessionClaims(forceRefresh = false)
        if (claims.role != SentinelRole.DEVICE || claims.deviceId != targetDeviceId) {
            Log.w(TAG, "Skipping command fetch: session is not bound DEVICE role for $targetDeviceId (role=${claims.role}).")
            return
        }
        val boundOwnerId = claims.ownerId
        if (boundOwnerId.isNullOrBlank() || (!targetOwnerId.isNullOrBlank() && targetOwnerId != boundOwnerId)) {
            Log.w(TAG, "FCM ownerId mismatch against authenticated DEVICE claims. Ignoring.")
            return
        }

        val verifyPublicKey = try {
            SecureCredentialStore.getCommandVerifyPublicKey(applicationContext)
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "Cannot verify command: secure storage unavailable", e)
            null
        }
        if (verifyPublicKey.isNullOrBlank()) {
            Log.e(TAG, "Command verification public key is missing; rejecting command $commandId.")
            updateCloudStatus(boundOwnerId, targetDeviceId, commandId, CommandLifecycleState.REJECTED, "Missing verification public key")
            return
        }

        val db = FirebaseFirestore.getInstance()
        val cmdRef = db.collection("users").document(boundOwnerId)
            .collection("devices").document(targetDeviceId)
            .collection("commands").document(commandId)

        val cmdDoc = cmdRef.get().await()
        if (!cmdDoc.exists()) {
            Log.w(TAG, "Referenced command $commandId does not exist in Firestore.")
            return
        }

        val currentStatus = CommandLifecycleState.fromWireName(cmdDoc.getString("status"))
        if (currentStatus != null && currentStatus in CommandLifecycleState.TERMINAL_STATES) {
            Log.i(TAG, "Command $commandId already in terminal state $currentStatus.")
            return
        }

        val envelope = SignedCommandEnvelope(
            commandId = cmdDoc.getString("commandId") ?: cmdDoc.id,
            ownerId = cmdDoc.getString("ownerId") ?: "",
            deviceId = cmdDoc.getString("deviceId") ?: "",
            commandType = cmdDoc.getString("commandType") ?: "",
            payloadJson = cmdDoc.getString("payloadJson") ?: "{}",
            issuedAt = cmdDoc.getLong("issuedAt") ?: 0L,
            expiresAt = cmdDoc.getLong("expiresAt") ?: 0L,
            nonce = cmdDoc.getString("nonce") ?: "",
            protocolVersion = cmdDoc.getLong("protocolVersion")?.toInt() ?: 0,
            signature = cmdDoc.getString("signature") ?: "",
            status = currentStatus?.name ?: CommandLifecycleState.AUTHORIZED.name
        )

        val dao = SentinelDatabase.getDatabase(applicationContext).sentinelDao()
        dao.insertCommand(
            CommandEntity(
                commandId = envelope.commandId,
                type = envelope.commandType,
                targetDeviceId = envelope.deviceId,
                senderId = cmdDoc.getString("senderId") ?: "",
                timestamp = envelope.issuedAt,
                payloadJson = envelope.payloadJson,
                status = CommandLifecycleState.VERIFYING.name,
                signature = envelope.signature,
                ownerId = envelope.ownerId,
                issuedAt = envelope.issuedAt,
                expiresAt = envelope.expiresAt,
                nonce = envelope.nonce,
                protocolVersion = envelope.protocolVersion
            )
        )

        updateCloudStatus(boundOwnerId, targetDeviceId, commandId, CommandLifecycleState.VERIFYING, "")

        val (terminalState, detail) = PolicyEnforcementManager.executeVerifiedSignedCommand(
            context = applicationContext,
            envelope = envelope,
            expectedDeviceId = targetDeviceId,
            expectedOwnerId = boundOwnerId,
            trustedPublicKeySpki = verifyPublicKey
        )

        val now = System.currentTimeMillis()
        dao.updateCommandLifecycle(
            commandId = envelope.commandId,
            status = terminalState.name,
            executedAt = now,
            errorMessage = if (terminalState == CommandLifecycleState.SUCCEEDED) "" else detail
        )
        dao.insertAuditLog(
            AuditLogEntity(
                timestamp = now,
                message = "FCM-triggered signed command ${envelope.commandType} (${envelope.commandId}): $terminalState - $detail",
                level = if (terminalState == CommandLifecycleState.SUCCEEDED) "INFO" else "WARNING",
                deviceId = targetDeviceId
            )
        )
        updateCloudStatus(
            ownerId = boundOwnerId,
            deviceId = targetDeviceId,
            commandId = commandId,
            status = terminalState,
            errorMessage = if (terminalState == CommandLifecycleState.SUCCEEDED) "" else detail
        )
    }

    private suspend fun updateCloudStatus(
        ownerId: String,
        deviceId: String,
        commandId: String,
        status: CommandLifecycleState,
        errorMessage: String
    ) {
        val ackResult = com.example.cloud.SentinelCloudFunctionsService.acknowledgeCommand(
            ownerId = ownerId,
            deviceId = deviceId,
            commandId = commandId,
            status = status,
            errorMessage = errorMessage
        )
        if (ackResult is com.example.cloud.CloudCallResult.Success) return

        try {
            val payload = hashMapOf<String, Any>(
                "status" to status.name,
                "executedAt" to System.currentTimeMillis(),
                "errorMessage" to errorMessage.take(256)
            )
            FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("devices").document(deviceId)
                .collection("commands").document(commandId)
                .update(payload)
                .await()
        } catch (e: Exception) {
            Log.w(TAG, "Failed updating cloud command status for $commandId: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SentinelFCM"
        private const val PREFS_NAME = "sentinel_prefs"
        private const val KEY_FCM_TOKEN = "fcm_token"
        const val WAKEUP_TYPE = "COMMAND_AVAILABLE"

        suspend fun syncTokenToFirestore(context: Context, token: String) {
            val claims = RoleSessionManager.fetchCurrentSessionClaims(forceRefresh = false)
            if (claims.role != SentinelRole.DEVICE) return
            val ownerId = claims.ownerId ?: return
            val deviceId = claims.deviceId ?: return

            try {
                FirebaseFirestore.getInstance()
                    .collection("users").document(ownerId)
                    .collection("devices").document(deviceId)
                    .set(mapOf("fcmToken" to token), SetOptions.merge())
                    .await()
                Log.i(TAG, "Synced FCM token to Firestore for device $deviceId")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to sync FCM token: ${e.message}")
            }
        }
    }
}
