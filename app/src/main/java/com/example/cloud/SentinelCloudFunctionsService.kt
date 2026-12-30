package com.example.cloud

import android.util.Log
import com.example.security.CommandLifecycleState
import com.example.security.CommandType
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

sealed class CloudCallResult<out T> {
    data class Success<T>(val value: T) : CloudCallResult<T>()
    data class Failure(
        val code: String,
        val message: String,
        val isBackendUnavailable: Boolean = false
    ) : CloudCallResult<Nothing>()
}

data class EnrollmentTokenResponse(
    val token: String,
    val expiresAt: Long,
    val ownerId: String,
    val qrUri: String
)

data class RedeemEnrollmentResponse(
    val ownerId: String,
    val deviceId: String,
    val deviceUid: String,
    val customToken: String,
    val commandVerifyPublicKeySpki: String
)

data class IssueCommandResponse(
    val commandId: String,
    val status: String,
    val fcmWakeupStatus: String,
    val fcmError: String?,
    val expiresAt: Long
)

data class BootstrapAdminResponse(
    val uid: String,
    val role: String,
    val ownerId: String
)

/**
 * Production Firebase Cloud Functions v2 client for SentinelX backend endpoints.
 * Converts network, unauthenticated, permission, and unimplemented backend errors
 * into explicit [CloudCallResult.Failure] values instead of crashing or faking success.
 */
object SentinelCloudFunctionsService {
    private const val TAG = "SentinelCloudFn"

    private fun functions(): FirebaseFunctions = FirebaseFunctions.getInstance()

    suspend fun bootstrapAdminRole(
        bootstrapSecret: String? = null
    ): CloudCallResult<BootstrapAdminResponse> {
        return invokeCallable("bootstrapAdminRole", buildMap {
            val trimmed = bootstrapSecret?.trim().orEmpty()
            if (trimmed.isNotEmpty()) {
                put("bootstrapSecret", trimmed)
            }
        }) { data ->
            BootstrapAdminResponse(
                uid = data["uid"] as? String ?: "",
                role = data["role"] as? String ?: "ADMIN",
                ownerId = data["ownerId"] as? String ?: (data["uid"] as? String ?: "")
            )
        }
    }

    suspend fun createEnrollmentToken(
        label: String? = null
    ): CloudCallResult<EnrollmentTokenResponse> {
        val cleanLabel = label?.trim().orEmpty()
        return invokeCallable("createEnrollmentToken", buildMap {
            if (cleanLabel.isNotEmpty()) put("label", cleanLabel)
        }) { data ->
            val token = data["token"] as? String
                ?: throw IllegalStateException("Missing token in backend response")
            val ownerId = data["ownerId"] as? String ?: ""
            val expiresAt = (data["expiresAt"] as? Number)?.toLong()
                ?: (System.currentTimeMillis() + 900_000L)
            val qrUri = data["qrUri"] as? String
                ?: "sentinelx://enroll?ownerId=$ownerId&token=$token"
            EnrollmentTokenResponse(
                token = token,
                expiresAt = expiresAt,
                ownerId = ownerId,
                qrUri = qrUri
            )
        }
    }

    suspend fun redeemEnrollmentToken(
        token: String,
        deviceId: String,
        manufacturer: String,
        model: String,
        androidVersion: String,
        securityPatch: String,
        provisioningLevel: String
    ): CloudCallResult<RedeemEnrollmentResponse> {
        val args = mapOf(
            "token" to token.trim(),
            "deviceId" to deviceId.trim(),
            "manufacturer" to manufacturer.trim(),
            "model" to model.trim(),
            "androidVersion" to androidVersion.trim(),
            "securityPatch" to securityPatch.trim(),
            "provisioningLevel" to provisioningLevel.trim()
        )
        return invokeCallable("redeemEnrollmentToken", args) { data ->
            val ownerId = data["ownerId"] as? String ?: ""
            val resolvedDeviceId = data["deviceId"] as? String ?: deviceId
            val deviceUid = data["deviceUid"] as? String ?: ""
            val customToken = data["customToken"] as? String ?: ""
            val verifyKey = data["commandVerifyPublicKeySpki"] as? String ?: ""
            if (ownerId.isBlank() || customToken.isBlank() || verifyKey.isBlank()) {
                throw IllegalStateException("Incomplete enrollment response from backend")
            }
            RedeemEnrollmentResponse(
                ownerId = ownerId,
                deviceId = resolvedDeviceId,
                deviceUid = deviceUid,
                customToken = customToken,
                commandVerifyPublicKeySpki = verifyKey
            )
        }
    }

    suspend fun issueCommand(
        ownerId: String,
        deviceId: String,
        commandType: CommandType,
        payloadJson: String = "{}",
        ttlMs: Long = 300_000L
    ): CloudCallResult<IssueCommandResponse> {
        val payloadMap = jsonObjectToMap(payloadJson)
        val args = mapOf(
            "ownerId" to ownerId.trim(),
            "deviceId" to deviceId.trim(),
            "commandType" to commandType.name,
            "payload" to payloadMap,
            "ttlMs" to ttlMs
        )
        return invokeCallable("issueCommand", args) { data ->
            IssueCommandResponse(
                commandId = data["commandId"] as? String ?: "",
                status = data["status"] as? String ?: CommandLifecycleState.AUTHORIZED.name,
                fcmWakeupStatus = data["fcmWakeupStatus"] as? String ?: "NO_TOKEN",
                fcmError = data["fcmError"] as? String,
                expiresAt = (data["expiresAt"] as? Number)?.toLong() ?: (System.currentTimeMillis() + ttlMs)
            )
        }
    }

    suspend fun acknowledgeCommand(
        ownerId: String,
        deviceId: String,
        commandId: String,
        status: CommandLifecycleState,
        errorMessage: String? = null
    ): CloudCallResult<Unit> {
        val args = buildMap<String, Any> {
            put("ownerId", ownerId.trim())
            put("deviceId", deviceId.trim())
            put("commandId", commandId.trim())
            put("status", status.name)
            if (!errorMessage.isNullOrBlank()) {
                put("errorMessage", errorMessage.take(256))
            }
        }
        return invokeCallable("acknowledgeCommand", args) { Unit }
    }

    suspend fun reportHeartbeat(
        ownerId: String,
        deviceId: String,
        telemetry: Map<String, Any?>
    ): CloudCallResult<Long> {
        val cleaned = telemetry.filterValues { it != null }.mapValues { it.value!! }
        val args = mapOf(
            "ownerId" to ownerId.trim(),
            "deviceId" to deviceId.trim(),
            "telemetry" to cleaned
        )
        return invokeCallable("reportHeartbeat", args) { data ->
            (data["serverTime"] as? Number)?.toLong() ?: System.currentTimeMillis()
        }
    }

    suspend fun revokeDevice(
        ownerId: String,
        deviceId: String
    ): CloudCallResult<Unit> {
        val args = mapOf(
            "ownerId" to ownerId.trim(),
            "deviceId" to deviceId.trim()
        )
        return invokeCallable("revokeDevice", args) { Unit }
    }

    private suspend fun <T> invokeCallable(
        name: String,
        data: Map<String, Any>,
        mapper: (Map<*, *>) -> T
    ): CloudCallResult<T> {
        return try {
            val result = functions().getHttpsCallable(name).call(data).await()
            val raw = result.getData() as? Map<*, *>
                ?: return CloudCallResult.Failure("INTERNAL", "Malformed response from $name")
            CloudCallResult.Success(mapper(raw))
        } catch (t: Throwable) {
            Log.w(TAG, "Cloud Function '$name' failed: ${t.message}")
            mapFunctionsException(t)
        }
    }

    internal fun mapFunctionsException(t: Throwable): CloudCallResult.Failure {
        return when (t) {
            is FirebaseFunctionsException -> {
                val codeName = t.code.name
                val unavailable = t.code == FirebaseFunctionsException.Code.UNAVAILABLE ||
                    t.code == FirebaseFunctionsException.Code.DEADLINE_EXCEEDED ||
                    t.code == FirebaseFunctionsException.Code.UNIMPLEMENTED ||
                    t.code == FirebaseFunctionsException.Code.NOT_FOUND
                val friendly = when (t.code) {
                    FirebaseFunctionsException.Code.UNAUTHENTICATED ->
                        "Sign in with a SentinelX Firebase account before performing cloud operations."
                    FirebaseFunctionsException.Code.PERMISSION_DENIED ->
                        t.message ?: "Permission denied by SentinelX backend."
                    FirebaseFunctionsException.Code.UNIMPLEMENTED,
                    FirebaseFunctionsException.Code.NOT_FOUND ->
                        t.message ?: "Cloud Functions endpoint is not deployed on this Firebase project yet."
                    FirebaseFunctionsException.Code.FAILED_PRECONDITION ->
                        t.message ?: "Backend precondition not met."
                    FirebaseFunctionsException.Code.UNAVAILABLE,
                    FirebaseFunctionsException.Code.DEADLINE_EXCEEDED ->
                        "SentinelX cloud backend is currently unreachable (offline or timed out)."
                    else -> t.message ?: "Cloud request failed ($codeName)."
                }
                CloudCallResult.Failure(codeName, friendly, unavailable)
            }
            is FirebaseNetworkException -> {
                CloudCallResult.Failure(
                    code = "UNAVAILABLE",
                    message = "Device appears offline. Cloud action cannot reach Firebase.",
                    isBackendUnavailable = true
                )
            }
            else -> {
                CloudCallResult.Failure(
                    code = "INTERNAL",
                    message = t.message ?: "Unexpected cloud integration error.",
                    isBackendUnavailable = false
                )
            }
        }
    }

    internal fun jsonObjectToMap(payloadJson: String): Map<String, Any> {
        val raw = payloadJson.trim()
        if (raw.isEmpty() || raw == "{}") return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val result = linkedMapOf<String, Any>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.get(key)
                if (value !== JSONObject.NULL) {
                    result[key] = value
                }
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
