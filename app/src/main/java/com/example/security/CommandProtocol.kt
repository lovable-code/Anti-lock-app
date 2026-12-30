package com.example.security

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Canonical remote command types supported by SentinelX v2 protocol.
 */
enum class CommandType {
    LOCK_DEVICE,
    UNLOCK_DEVICE,
    LOST_MODE,
    EXIT_LOST_MODE,
    RING_DEVICE,
    STOP_RING,
    SYNC_DEVICE,
    UPDATE_POLICY,
    WIPE_DEVICE,
    REVOKE_DEVICE;

    companion object {
        fun fromWireName(raw: String?): CommandType? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = false) }
        }

        fun normalizeUiCommandName(raw: String?): CommandType {
            val cleaned = raw?.trim()?.uppercase().orEmpty()
            return when (cleaned) {
                "LOCK", "LOCK_DEVICE", "TIMED_LOCK" -> LOCK_DEVICE
                "UNLOCK", "UNLOCK_DEVICE" -> UNLOCK_DEVICE
                "START_LOST_MODE", "LOST_MODE" -> LOST_MODE
                "STOP_LOST_MODE", "EXIT_LOST_MODE" -> EXIT_LOST_MODE
                "PLAY_ALARM", "ALARM_SIREN", "SIREN", "RING_DEVICE" -> RING_DEVICE
                "STOP_ALARM", "STOP_RING" -> STOP_RING
                "UPDATE_POLICY" -> UPDATE_POLICY
                "WIPE", "WIPE_DEVICE" -> WIPE_DEVICE
                "REVOKE", "REVOKE_DEVICE" -> REVOKE_DEVICE
                "GET_STATUS", "REQUEST_LOCATION", "SYNC_DEVICE" -> SYNC_DEVICE
                else -> SYNC_DEVICE
            }
        }
    }
}

/**
 * Canonical command lifecycle states shared 1:1 between Backend, Firestore, and Android Room.
 */
enum class CommandLifecycleState {
    CREATED,
    AUTHORIZED,
    DELIVERED,
    RECEIVED,
    VERIFYING,
    EXECUTING,
    SUCCEEDED,
    FAILED,
    EXPIRED,
    REJECTED;

    fun canTransitionTo(next: CommandLifecycleState): Boolean {
        if (this == next) return false
        return ALLOWED_TRANSITIONS[this]?.contains(next) == true
    }

    companion object {
        val TERMINAL_STATES: Set<CommandLifecycleState> = setOf(
            SUCCEEDED, FAILED, EXPIRED, REJECTED
        )

        val ALLOWED_TRANSITIONS: Map<CommandLifecycleState, Set<CommandLifecycleState>> = mapOf(
            CREATED to setOf(AUTHORIZED, REJECTED, EXPIRED),
            AUTHORIZED to setOf(DELIVERED, RECEIVED, EXPIRED, REJECTED),
            DELIVERED to setOf(RECEIVED, EXPIRED, REJECTED),
            RECEIVED to setOf(VERIFYING, EXPIRED, REJECTED),
            VERIFYING to setOf(EXECUTING, EXPIRED, REJECTED, FAILED),
            EXECUTING to setOf(SUCCEEDED, FAILED),
            SUCCEEDED to emptySet(),
            FAILED to emptySet(),
            EXPIRED to emptySet(),
            REJECTED to emptySet()
        )

        fun fromWireName(raw: String?): CommandLifecycleState? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        }
    }
}

/**
 * Signed command envelope issued by SentinelX backend Cloud Functions.
 * All fields except [signature] are bound into the canonical ECDSA P-256 signing payload.
 */
data class SignedCommandEnvelope(
    val commandId: String,
    val ownerId: String,
    val deviceId: String,
    val commandType: String,
    val payloadJson: String,
    val issuedAt: Long,
    val expiresAt: Long,
    val nonce: String,
    val protocolVersion: Int = PROTOCOL_VERSION,
    val signature: String,
    val status: String = CommandLifecycleState.AUTHORIZED.name
) {
    companion object {
        const val PROTOCOL_VERSION = 2
        const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
        const val MAX_FUTURE_CLOCK_SKEW_MS = 300_000L // 5 minutes
        const val MAX_COMMAND_TTL_MS = 86_400_000L // 24 hours
    }
}

/**
 * Result of verifying a [SignedCommandEnvelope].
 */
sealed class CommandVerificationResult {
    data class Valid(
        val commandType: CommandType,
        val payloadObject: JSONObject
    ) : CommandVerificationResult()

    data class Invalid(
        val terminalState: CommandLifecycleState,
        val reason: String
    ) : CommandVerificationResult()
}

/**
 * Byte-for-byte canonical signing payload builder shared between Kotlin and TypeScript backend.
 *
 * Format:
 *   v2|<commandId>|<ownerId>|<deviceId>|<commandType>|<issuedAt>|<expiresAt>|<nonce>|<protocolVersion>|<base64url(payloadJson)>
 *
 * Base64URL encoding (without padding) of payloadJson eliminates delimiter injection risks.
 */
object CommandCanonicalizer {

    fun base64UrlEncodeNoPadding(bytes: ByteArray): String {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun base64UrlDecodeNoPadding(encoded: String): ByteArray {
        return Base64.getUrlDecoder().decode(encoded)
    }

    fun buildSigningPayload(envelope: SignedCommandEnvelope): String {
        val payloadBytes = envelope.payloadJson.toByteArray(StandardCharsets.UTF_8)
        val payloadB64Url = base64UrlEncodeNoPadding(payloadBytes)
        return listOf(
            "v2",
            envelope.commandId.trim(),
            envelope.ownerId.trim(),
            envelope.deviceId.trim(),
            envelope.commandType.trim(),
            envelope.issuedAt.toString(),
            envelope.expiresAt.toString(),
            envelope.nonce.trim(),
            envelope.protocolVersion.toString(),
            payloadB64Url
        ).joinToString("|")
    }
}

/**
 * Zero-trust ECDSA P-256 (SHA256withECDSA, ASN.1 DER) verifier for remote commands.
 * Never executes commands when public key is absent, malformed, or verification fails.
 */
object CommandSignatureVerifier {

    fun parseSpkiPublicKey(publicKeySpki: String): PublicKey? {
        val trimmed = publicKeySpki.trim()
        if (trimmed.isBlank()) return null
        return try {
            val cleaned = trimmed
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replace("\\s".toRegex(), "")
            val keyBytes = Base64.getDecoder().decode(cleaned)
            val keySpec = X509EncodedKeySpec(keyBytes)
            KeyFactory.getInstance("EC").generatePublic(keySpec)
        } catch (_: Exception) {
            null
        }
    }

    fun verifyEnvelope(
        envelope: SignedCommandEnvelope,
        expectedDeviceId: String,
        expectedOwnerId: String,
        trustedPublicKeySpki: String,
        nowMs: Long = System.currentTimeMillis(),
        isCommandIdProcessed: (String) -> Boolean = { false },
        isNonceProcessed: (String) -> Boolean = { false }
    ): CommandVerificationResult {
        // 1. Protocol version check
        if (envelope.protocolVersion != SignedCommandEnvelope.PROTOCOL_VERSION) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Unsupported protocolVersion: ${envelope.protocolVersion}"
            )
        }

        // 2. Mandatory field integrity
        if (envelope.commandId.isBlank() ||
            envelope.ownerId.isBlank() ||
            envelope.deviceId.isBlank() ||
            envelope.nonce.isBlank() ||
            envelope.signature.isBlank()
        ) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Command envelope is missing required security fields"
            )
        }

        // Prevent delimiter injection inside canonical string segments
        val segments = listOf(
            envelope.commandId,
            envelope.ownerId,
            envelope.deviceId,
            envelope.commandType,
            envelope.nonce
        )
        if (segments.any { it.contains('|') || it.contains('\n') || it.contains('\r') }) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Command envelope contains forbidden delimiter characters"
            )
        }

        // 3. Supported command type check
        val commandType = CommandType.fromWireName(envelope.commandType)
            ?: return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Unsupported command type: ${envelope.commandType}"
            )

        // 4. Exact target device & owner checks (never substring matching)
        if (expectedDeviceId.isBlank() || envelope.deviceId != expectedDeviceId) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Command target deviceId mismatch"
            )
        }
        if (expectedOwnerId.isBlank() || envelope.ownerId != expectedOwnerId) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Command ownerId mismatch"
            )
        }

        // 5. Timing & expiry validation
        if (envelope.issuedAt <= 0L || envelope.expiresAt <= envelope.issuedAt) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Invalid command timestamp range"
            )
        }
        if (envelope.expiresAt - envelope.issuedAt > SignedCommandEnvelope.MAX_COMMAND_TTL_MS) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Command TTL exceeds maximum allowed window"
            )
        }
        if (envelope.issuedAt > nowMs + SignedCommandEnvelope.MAX_FUTURE_CLOCK_SKEW_MS) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Command issuedAt is too far in the future"
            )
        }
        if (nowMs > envelope.expiresAt) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.EXPIRED,
                "Command expired at ${envelope.expiresAt}"
            )
        }

        // 6. Replay protection (commandId and nonce)
        if (isCommandIdProcessed(envelope.commandId)) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Duplicate commandId rejected (replay protection)"
            )
        }
        if (isNonceProcessed(envelope.nonce)) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Duplicate nonce rejected (replay protection)"
            )
        }

        // 7. JSON payload validity check
        val payloadObj = try {
            val raw = envelope.payloadJson.trim()
            if (raw.isEmpty()) JSONObject() else JSONObject(raw)
        } catch (e: Exception) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Malformed JSON command payload"
            )
        }

        // 8. Parse trusted server verification public key (fail closed)
        val publicKey = parseSpkiPublicKey(trustedPublicKeySpki)
            ?: return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Trusted backend verification public key is unavailable or invalid"
            )

        // 9. Verify ECDSA P-256 signature over canonical payload
        val signatureBytes = try {
            Base64.getDecoder().decode(envelope.signature.trim())
        } catch (_: Exception) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Malformed Base64 signature encoding"
            )
        }

        val isSigValid = try {
            val canonicalBytes = CommandCanonicalizer.buildSigningPayload(envelope)
                .toByteArray(StandardCharsets.UTF_8)
            val sig = Signature.getInstance(SignedCommandEnvelope.SIGNATURE_ALGORITHM)
            sig.initVerify(publicKey)
            sig.update(canonicalBytes)
            sig.verify(signatureBytes)
        } catch (_: Exception) {
            false
        }

        if (!isSigValid) {
            return CommandVerificationResult.Invalid(
                CommandLifecycleState.REJECTED,
                "Cryptographic signature verification failed"
            )
        }

        return CommandVerificationResult.Valid(commandType = commandType, payloadObject = payloadObj)
    }
}
