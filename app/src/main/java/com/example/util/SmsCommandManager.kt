package com.example.util

import android.content.Context
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import com.example.data.AuditLogEntity
import com.example.data.SentinelDatabase
import com.example.security.SecureCredentialStore
import com.example.security.SecureStorageUnavailableException
import com.example.service.DeviceAgentManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class ParsedSmsCommand(
    val action: String, // "LOCK" or "UNLOCK"
    val counter: Long,
    val hmac: String,
    val expiresAtEpochSec: Long? = null,
    val version: Int = 1
)

sealed class SmsProcessResult {
    data class Success(val action: String, val counter: Long) : SmsProcessResult()
    data class Rejected(val reason: String) : SmsProcessResult()
    object Ignored : SmsProcessResult()
}

/**
 * Offline Out-of-Band SMS Command Channel for SentinelX.
 *
 * Supported formats:
 * - v2 (recommended, includes expiry): SX2 <LOCK|UNLOCK> <counter> <expiresAtEpochSec> <hmac>
 *   HMAC-SHA256 over "SX2:<CMD>:<counter>:<expiresAtEpochSec>"
 * - v1 (legacy compat):                SX <LOCK|UNLOCK> <counter> <hmac>
 *   HMAC-SHA256 over "<CMD>:<counter>"
 *
 * Security guarantees:
 * - Secrets stored ONLY in Keystore-backed [SecureCredentialStore] (never plaintext Firestore).
 * - Constant-time HMAC-SHA256 comparison via [MessageDigest.isEqual].
 * - Strictly monotonic counter committed synchronously before execution.
 * - Optional authorized admin sender phone-number allowlist.
 * - Expiry validation on v2 messages.
 * - Fails closed when encrypted storage is unavailable.
 */
object SmsCommandManager {

    private const val TAG = "SmsCommandManager"
    private val smsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun generateSharedSecret(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun computeHmacSha256(data: String, secretHex: String): String {
        return try {
            val keyBytes = hexStringToByteArray(secretHex)
            val secretKey = SecretKeySpec(keyBytes, "HmacSHA256")
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(secretKey)
            val hmacBytes = mac.doFinal(data.toByteArray(Charsets.UTF_8))
            hmacBytes.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error calculating HMAC-SHA256", e)
            ""
        }
    }

    fun verifyHmac(data: String, receivedHmac: String, secretHex: String): Boolean {
        if (receivedHmac.isBlank() || secretHex.isBlank()) return false
        val expectedHmac = computeHmacSha256(data, secretHex)
        if (expectedHmac.isBlank()) return false
        return MessageDigest.isEqual(
            expectedHmac.lowercase().toByteArray(Charsets.UTF_8),
            receivedHmac.lowercase().toByteArray(Charsets.UTF_8)
        )
    }

    fun parseSmsCommand(body: String): ParsedSmsCommand? {
        val parts = body.trim().split("\\s+".toRegex())
        return when {
            parts.size == 5 && parts[0].equals("SX2", ignoreCase = true) -> {
                val action = parts[1].uppercase()
                if (action != "LOCK" && action != "UNLOCK") return null
                val counter = parts[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
                val expiresAt = parts[3].toLongOrNull()?.takeIf { it > 0L } ?: return null
                val hmac = parts[4].trim().takeIf { it.isNotBlank() } ?: return null
                ParsedSmsCommand(
                    action = action,
                    counter = counter,
                    hmac = hmac,
                    expiresAtEpochSec = expiresAt,
                    version = 2
                )
            }
            parts.size == 4 && parts[0].equals("SX", ignoreCase = true) -> {
                val action = parts[1].uppercase()
                if (action != "LOCK" && action != "UNLOCK") return null
                val counter = parts[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
                val hmac = parts[3].trim().takeIf { it.isNotBlank() } ?: return null
                ParsedSmsCommand(
                    action = action,
                    counter = counter,
                    hmac = hmac,
                    expiresAtEpochSec = null,
                    version = 1
                )
            }
            else -> null
        }
    }

    fun saveDeviceSharedSecret(context: Context, secretHex: String) {
        if (secretHex.isBlank()) return
        SecureCredentialStore.setSmsSharedSecret(context, secretHex)
    }

    fun getDeviceSharedSecret(context: Context): String? {
        return try {
            SecureCredentialStore.getSmsSharedSecret(context)
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "Secure storage unavailable reading SMS secret", e)
            null
        }
    }

    fun setAuthorizedSenders(context: Context, phoneNumbers: Set<String>) {
        SecureCredentialStore.setAllowedSmsSenders(context, phoneNumbers)
    }

    fun getAuthorizedSenders(context: Context): Set<String> {
        return try {
            SecureCredentialStore.getAllowedSmsSenders(context)
        } catch (_: SecureStorageUnavailableException) {
            emptySet()
        }
    }

    @Synchronized
    fun processIncomingSms(
        context: Context,
        fullMessageBody: String,
        senderNumber: String? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): SmsProcessResult {
        val parsed = parseSmsCommand(fullMessageBody) ?: return SmsProcessResult.Ignored

        val sharedSecret = try {
            SecureCredentialStore.getSmsSharedSecret(context)
        } catch (e: SecureStorageUnavailableException) {
            return SmsProcessResult.Rejected("Secure storage unavailable")
        }

        if (sharedSecret.isNullOrBlank()) {
            Log.w(TAG, "[SMS_AUTH] Rejected command: No shared secret configured.")
            return SmsProcessResult.Rejected("No shared secret configured")
        }

        // Sender allowlist enforcement (when configured)
        val allowedSenders = getAuthorizedSenders(context)
        if (allowedSenders.isNotEmpty()) {
            val normalizedSender = senderNumber?.let { SecureCredentialStore.normalizePhone(it) }.orEmpty()
            if (normalizedSender.isBlank() || !allowedSenders.contains(normalizedSender)) {
                logSmsAudit(context, parsed.action, parsed.counter, false, "Unauthorized SMS sender")
                return SmsProcessResult.Rejected("Unauthorized sender")
            }
        }

        // Expiry check for v2 messages
        if (parsed.version == 2 && parsed.expiresAtEpochSec != null && nowEpochSec > parsed.expiresAtEpochSec) {
            logSmsAudit(context, parsed.action, parsed.counter, false, "Expired v2 SMS command")
            return SmsProcessResult.Rejected("Command expired")
        }

        val lastCounter = try {
            SecureCredentialStore.getLastSmsCounter(context)
        } catch (_: SecureStorageUnavailableException) {
            return SmsProcessResult.Rejected("Secure storage unavailable")
        }

        if (parsed.counter <= lastCounter) {
            logSmsAudit(context, parsed.action, parsed.counter, false, "Replayed/stale counter")
            return SmsProcessResult.Rejected("Counter ${parsed.counter} not greater than $lastCounter")
        }

        val payloadToVerify = if (parsed.version == 2) {
            "SX2:${parsed.action}:${parsed.counter}:${parsed.expiresAtEpochSec}"
        } else {
            "${parsed.action}:${parsed.counter}"
        }

        if (!verifyHmac(payloadToVerify, parsed.hmac, sharedSecret)) {
            logSmsAudit(context, parsed.action, parsed.counter, false, "HMAC verification failed")
            return SmsProcessResult.Rejected("Invalid HMAC")
        }

        // Persist monotonic counter synchronously BEFORE executing action
        try {
            SecureCredentialStore.commitSmsCounter(context, parsed.counter)
        } catch (_: SecureStorageUnavailableException) {
            return SmsProcessResult.Rejected("Failed to persist monotonic counter securely")
        }

        val commandId = "sms_${parsed.counter}"
        if (parsed.action == "LOCK") {
            val cmd = AuthenticatedRemoteCommand(
                commandId = commandId,
                deviceId = DeviceAgentManager.getLocalDeviceId(context),
                commandType = "LOCK",
                issuedAt = nowEpochSec * 1000L,
                expiresAt = (parsed.expiresAtEpochSec ?: (nowEpochSec + 600L)) * 1000L,
                signature = parsed.hmac
            )
            PolicyEnforcementManager.executeAuthenticatedCommand(context, cmd, smsScope)
        } else {
            if (PolicyEnforcementManager.isCommandProcessed(context, commandId)) {
                return SmsProcessResult.Rejected("Duplicate command ID $commandId")
            }
            PolicyEnforcementManager.markCommandProcessed(context, commandId)
            PolicyEnforcementManager.performAuthorizedLocalUnlock(
                context,
                "SMS Authorized Unlock (counter=${parsed.counter})"
            )
        }

        logSmsAudit(context, parsed.action, parsed.counter, true, "Authenticated SMS v${parsed.version} executed")
        return SmsProcessResult.Success(parsed.action, parsed.counter)
    }

    // --- Admin Out-of-Band Device Registry (Encrypted Local Only — NEVER Firestore Plaintext) ---

    fun setTargetDevicePhoneNumber(context: Context, deviceId: String, phoneNumber: String) {
        SecureCredentialStore.getEncryptedPrefs(context)
            .edit().putString("admin_phone_$deviceId", phoneNumber.trim()).commit()
    }

    fun getTargetDevicePhoneNumber(context: Context, deviceId: String): String {
        return try {
            SecureCredentialStore.getEncryptedPrefs(context)
                .getString("admin_phone_$deviceId", "") ?: ""
        } catch (_: SecureStorageUnavailableException) {
            ""
        }
    }

    fun setTargetDeviceSmsSecret(context: Context, deviceId: String, secretHex: String) {
        require(secretHex.trim().length == 64) { "SMS shared secret must be 32 bytes (64 hex chars)" }
        SecureCredentialStore.getEncryptedPrefs(context)
            .edit().putString("admin_secret_$deviceId", secretHex.trim().lowercase()).commit()
    }

    fun getTargetDeviceSmsSecret(context: Context, deviceId: String): String {
        return try {
            SecureCredentialStore.getEncryptedPrefs(context)
                .getString("admin_secret_$deviceId", "") ?: ""
        } catch (_: SecureStorageUnavailableException) {
            ""
        }
    }

    @Synchronized
    fun getNextAdminSmsCounter(context: Context, deviceId: String): Long {
        val encPrefs = SecureCredentialStore.getEncryptedPrefs(context)
        val key = "admin_counter_$deviceId"
        val next = encPrefs.getLong(key, 0L) + 1L
        encPrefs.edit().putLong(key, next).commit()
        return next
    }

    fun buildSignedSmsV2(action: String, counter: Long, expiresAtEpochSec: Long, secretHex: String): String {
        val upperAction = action.uppercase()
        require(upperAction == "LOCK" || upperAction == "UNLOCK") { "Unsupported SMS action: $action" }
        val hmac = computeHmacSha256("SX2:$upperAction:$counter:$expiresAtEpochSec", secretHex)
        return "SX2 $upperAction $counter $expiresAtEpochSec $hmac"
    }

    fun sendSmsCommand(
        context: Context,
        deviceId: String,
        action: String,
        ttlSeconds: Long = 300L,
        onResult: (Boolean, String) -> Unit
    ) {
        val phoneNumber = getTargetDevicePhoneNumber(context, deviceId)
        if (phoneNumber.isBlank()) {
            onResult(false, "No target phone number set for device $deviceId.")
            return
        }

        val secret = getTargetDeviceSmsSecret(context, deviceId)
        if (secret.isBlank()) {
            onResult(false, "No out-of-band SMS shared secret provisioned for device $deviceId.")
            return
        }

        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.SEND_SMS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val autoGranted = DeviceAdminHelper.setPermissionGrantState(context, android.Manifest.permission.SEND_SMS, true)
            if (!autoGranted && androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.SEND_SMS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                onResult(false, "SEND_SMS permission not granted.")
                return
            }
        }

        try {
            val counter = getNextAdminSmsCounter(context, deviceId)
            val expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + ttlSeconds
            val messageBody = buildSignedSmsV2(action, counter, expiresAtEpochSec, secret)

            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            } ?: run {
                onResult(false, "SMS service is unavailable on this device.")
                return
            }

            if (messageBody.length > 160) {
                val parts = smsManager.divideMessage(messageBody)
                smsManager.sendMultipartTextMessage(phoneNumber, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(phoneNumber, null, messageBody, null, null)
            }
            onResult(true, "Sent signed SMS v2 ${action.uppercase()} command (counter=$counter).")
        } catch (e: Exception) {
            Log.e(TAG, "Failed sending SMS command", e)
            onResult(false, "Failed to send SMS: ${e.message}")
        }
    }

    private fun hexStringToByteArray(s: String): ByteArray {
        val clean = s.trim()
        require(clean.isNotEmpty() && clean.length % 2 == 0) { "Hex secret must be non-empty and even length" }
        val data = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            val high = Character.digit(clean[i], 16)
            val low = Character.digit(clean[i + 1], 16)
            require(high != -1 && low != -1) { "Invalid hex character in secret" }
            data[i / 2] = ((high shl 4) + low).toByte()
            i += 2
        }
        return data
    }

    private fun logSmsAudit(
        context: Context,
        action: String,
        counter: Long,
        success: Boolean,
        detail: String
    ) {
        smsScope.launch {
            try {
                val appContext = context.applicationContext ?: context
                val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
                dao.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "SMS_COMMAND: $action [counter=$counter] ${if (success) "ACCEPTED" else "REJECTED"}: $detail",
                        level = if (success) "INFO" else "WARNING",
                        deviceId = DeviceAgentManager.getLocalDeviceId(appContext)
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error writing SMS audit log", e)
            }
        }
    }
}
