package com.example.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Thrown when Android Keystore / EncryptedSharedPreferences cannot be safely initialized.
 * SentinelX strictly fails closed and never silently downgrades to plaintext SharedPreferences.
 */
class SecureStorageUnavailableException(message: String, cause: Throwable? = null) :
    SecurityException(message, cause)

/**
 * Centralized, fail-closed encrypted credential and replay-state store backed by Android Keystore.
 *
 * Guarantees:
 * - Zero silent fallback to unencrypted SharedPreferences.
 * - PBKDF2-HMAC-SHA256 (120,000 iterations) for Owner PIN and CSPRNG offline recovery token hashing.
 * - Zero derivation of recovery tokens from ANDROID_ID, Build.SERIAL, or public device properties.
 * - Synchronous commit() for monotonic counters, replay sets, and policy state.
 */
object SecureCredentialStore {
    private const val TAG = "SecureCredentialStore"
    const val ENCRYPTED_PREFS_NAME = "sentinel_secure_vault_v2"

    private const val KEY_DEVICE_ID = "v2_device_id"
    private const val KEY_OWNER_ID = "v2_owner_id"
    private const val KEY_ENROLLMENT_STATE = "v2_enrollment_state"
    private const val KEY_COMMAND_PUBLIC_KEY = "v2_command_verify_pubkey_spki"
    private const val KEY_SMS_SECRET = "v2_sms_shared_secret"
    private const val KEY_SMS_LAST_COUNTER = "v2_sms_last_accepted_counter"
    private const val KEY_SMS_ALLOWED_SENDERS = "v2_sms_allowed_senders"
    private const val KEY_PIN_SALT = "v2_pin_salt"
    private const val KEY_PIN_HASH = "v2_pin_pbkdf2_hash"
    private const val KEY_RECOVERY_SALT = "v2_recovery_salt"
    private const val KEY_RECOVERY_HASH = "v2_recovery_pbkdf2_hash"
    private const val KEY_PROCESSED_COMMAND_IDS = "v2_processed_command_ids"
    private const val KEY_PROCESSED_NONCES = "v2_processed_nonces"

    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_ITERATIONS = 120_000
    private const val PBKDF2_KEY_LENGTH_BITS = 256
    private const val MAX_REPLAY_ENTRIES = 200

    private val secureRandom = SecureRandom()
    private const val RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // unambiguous 32 chars

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    @Volatile
    private var cachedAppContextRef: WeakReference<Context>? = null

    @Volatile
    private var testOverridePrefs: SharedPreferences? = null

    /**
     * Strictly for local JVM unit tests where Android Keystore provider is unavailable.
     * Production builds never invoke this method.
     */
    @androidx.annotation.VisibleForTesting
    fun installTestPreferences(prefs: SharedPreferences?) {
        synchronized(this) {
            testOverridePrefs = prefs
            cachedPrefs = null
            cachedAppContextRef = null
        }
    }

    /**
     * Returns Keystore-backed [EncryptedSharedPreferences], throwing [SecureStorageUnavailableException]
     * if encrypted storage cannot be initialized. Never returns unencrypted prefs in production.
     */
    @Throws(SecureStorageUnavailableException::class)
    fun getEncryptedPrefs(context: Context): SharedPreferences {
        testOverridePrefs?.let { return it }

        val appContext = context.applicationContext ?: context
        val existing = cachedPrefs
        if (existing != null && cachedAppContextRef?.get() === appContext) {
            return existing
        }

        synchronized(this) {
            testOverridePrefs?.let { return it }
            val recheck = cachedPrefs
            if (recheck != null && cachedAppContextRef?.get() === appContext) {
                return recheck
            }

            try {
                val masterKey = MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()

                val created = EncryptedSharedPreferences.create(
                    appContext,
                    ENCRYPTED_PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
                cachedPrefs = created
                cachedAppContextRef = WeakReference(appContext)
                return created
            } catch (e: Exception) {
                Log.e(TAG, "EncryptedSharedPreferences initialization failed. Failing closed.", e)
                throw SecureStorageUnavailableException(
                    "Android Keystore encrypted storage is unavailable. Refusing insecure plaintext fallback.",
                    e
                )
            }
        }
    }

    fun isAvailable(context: Context): Boolean {
        return try {
            getEncryptedPrefs(context)
            true
        } catch (_: SecureStorageUnavailableException) {
            false
        }
    }

    // --- Identity & Provisioning Metadata ---

    fun getDeviceId(context: Context): String? = getEncryptedPrefs(context).getString(KEY_DEVICE_ID, null)

    fun setDeviceId(context: Context, deviceId: String) {
        getEncryptedPrefs(context).edit().putString(KEY_DEVICE_ID, deviceId.trim()).commit()
    }

    fun getOwnerId(context: Context): String? = getEncryptedPrefs(context).getString(KEY_OWNER_ID, null)

    fun setOwnerId(context: Context, ownerId: String) {
        getEncryptedPrefs(context).edit().putString(KEY_OWNER_ID, ownerId.trim()).commit()
    }

    fun getEnrollmentState(context: Context): String {
        return getEncryptedPrefs(context).getString(KEY_ENROLLMENT_STATE, "UNENROLLED") ?: "UNENROLLED"
    }

    fun setEnrollmentState(context: Context, state: String) {
        getEncryptedPrefs(context).edit().putString(KEY_ENROLLMENT_STATE, state.trim().uppercase()).commit()
    }

    // --- Backend ECDSA P-256 Command Verification Public Key ---

    fun getCommandVerifyPublicKey(context: Context): String? {
        val stored = getEncryptedPrefs(context).getString(KEY_COMMAND_PUBLIC_KEY, null)
        if (!stored.isNullOrBlank()) return stored
        return null
    }

    fun setCommandVerifyPublicKey(context: Context, spkiPublicKey: String) {
        require(CommandSignatureVerifier.parseSpkiPublicKey(spkiPublicKey) != null) {
            "Invalid ECDSA P-256 SPKI public key"
        }
        getEncryptedPrefs(context).edit().putString(KEY_COMMAND_PUBLIC_KEY, spkiPublicKey.trim()).commit()
    }

    // --- Replay Protection (Command IDs & Nonces) ---

    fun isCommandIdProcessed(context: Context, commandId: String): Boolean {
        if (commandId.isBlank()) return false
        return getBoundedList(context, KEY_PROCESSED_COMMAND_IDS).contains(commandId)
    }

    fun markCommandIdProcessed(context: Context, commandId: String) {
        if (commandId.isBlank()) return
        prependBoundedList(context, KEY_PROCESSED_COMMAND_IDS, commandId)
    }

    fun isNonceProcessed(context: Context, nonce: String): Boolean {
        if (nonce.isBlank()) return false
        return getBoundedList(context, KEY_PROCESSED_NONCES).contains(nonce)
    }

    fun markNonceProcessed(context: Context, nonce: String) {
        if (nonce.isBlank()) return
        prependBoundedList(context, KEY_PROCESSED_NONCES, nonce)
    }

    private fun getBoundedList(context: Context, key: String): List<String> {
        val raw = getEncryptedPrefs(context).getString(key, "") ?: ""
        return if (raw.isBlank()) emptyList() else raw.split(",").filter { it.isNotBlank() }
    }

    private fun prependBoundedList(context: Context, key: String, value: String) {
        val list = getBoundedList(context, key).toMutableList()
        list.remove(value)
        list.add(0, value)
        val trimmed = list.take(MAX_REPLAY_ENTRIES)
        getEncryptedPrefs(context).edit().putString(key, trimmed.joinToString(",")).commit()
    }

    // --- SMS Offline Channel Secrets & Monotonic Counter ---

    fun getSmsSharedSecret(context: Context): String? {
        return getEncryptedPrefs(context).getString(KEY_SMS_SECRET, null)
    }

    fun setSmsSharedSecret(context: Context, secretHex: String) {
        require(secretHex.trim().length == 64) { "SMS shared secret must be 32 bytes (64 hex chars)" }
        getEncryptedPrefs(context).edit().putString(KEY_SMS_SECRET, secretHex.trim().lowercase()).commit()
    }

    fun getLastSmsCounter(context: Context): Long {
        return getEncryptedPrefs(context).getLong(KEY_SMS_LAST_COUNTER, 0L)
    }

    fun commitSmsCounter(context: Context, counter: Long) {
        getEncryptedPrefs(context).edit().putLong(KEY_SMS_LAST_COUNTER, counter).commit()
    }

    fun getAllowedSmsSenders(context: Context): Set<String> {
        val raw = getEncryptedPrefs(context).getString(KEY_SMS_ALLOWED_SENDERS, "") ?: ""
        return if (raw.isBlank()) emptySet() else raw.split(",").map { normalizePhone(it) }.filter { it.isNotBlank() }.toSet()
    }

    fun setAllowedSmsSenders(context: Context, senders: Set<String>) {
        val normalized = senders.map { normalizePhone(it) }.filter { it.isNotBlank() }.toSet()
        getEncryptedPrefs(context).edit().putString(KEY_SMS_ALLOWED_SENDERS, normalized.joinToString(",")).commit()
    }

    fun normalizePhone(phone: String): String {
        return phone.filter { it.isDigit() || it == '+' }
    }

    // --- Owner PIN (PBKDF2-HMAC-SHA256) ---

    fun hasOwnerPin(context: Context): Boolean {
        return !getEncryptedPrefs(context).getString(KEY_PIN_HASH, null).isNullOrBlank()
    }

    fun setOwnerPin(context: Context, pin: String) {
        require(pin.length >= 4) { "Owner PIN must be at least 4 characters" }
        val salt = generateRandomHex(16)
        val hash = pbkdf2Hash(pin, salt)
        getEncryptedPrefs(context).edit()
            .putString(KEY_PIN_SALT, salt)
            .putString(KEY_PIN_HASH, hash)
            .commit()
    }

    fun verifyOwnerPin(context: Context, enteredPin: String): Boolean {
        if (enteredPin.isEmpty()) return false
        val prefs = getEncryptedPrefs(context)
        val salt = prefs.getString(KEY_PIN_SALT, null) ?: return false
        val expectedHash = prefs.getString(KEY_PIN_HASH, null) ?: return false
        val candidateHash = pbkdf2Hash(enteredPin, salt)
        return constantTimeEquals(candidateHash, expectedHash)
    }

    // --- CSPRNG Offline Recovery Token (NEVER derived from ANDROID_ID or Build.SERIAL) ---

    fun hasRecoveryToken(context: Context): Boolean {
        return !getEncryptedPrefs(context).getString(KEY_RECOVERY_HASH, null).isNullOrBlank()
    }

    /**
     * Generates a new cryptographically random 12-character offline recovery token,
     * stores ONLY its salted PBKDF2 hash in encrypted storage, and returns the plaintext token
     * strictly once for the administrator to record securely.
     */
    fun generateAndStoreRecoveryToken(context: Context): String {
        val tokenBuilder = StringBuilder(12)
        repeat(12) {
            tokenBuilder.append(RECOVERY_ALPHABET[secureRandom.nextInt(RECOVERY_ALPHABET.length)])
        }
        val token = tokenBuilder.toString()
        val salt = generateRandomHex(16)
        val hash = pbkdf2Hash(token, salt)
        getEncryptedPrefs(context).edit()
            .putString(KEY_RECOVERY_SALT, salt)
            .putString(KEY_RECOVERY_HASH, hash)
            .commit()
        return token
    }

    fun verifyRecoveryToken(context: Context, enteredToken: String): Boolean {
        val normalized = enteredToken.trim().uppercase().replace("-", "").replace(" ", "")
        if (normalized.isEmpty()) return false
        val prefs = getEncryptedPrefs(context)
        val salt = prefs.getString(KEY_RECOVERY_SALT, null) ?: return false
        val expectedHash = prefs.getString(KEY_RECOVERY_HASH, null) ?: return false
        val candidateHash = pbkdf2Hash(normalized, salt)
        return constantTimeEquals(candidateHash, expectedHash)
    }

    fun clearOnRevoke(context: Context) {
        getEncryptedPrefs(context).edit()
            .putString(KEY_ENROLLMENT_STATE, "REVOKED")
            .remove(KEY_COMMAND_PUBLIC_KEY)
            .remove(KEY_SMS_SECRET)
            .remove(KEY_SMS_ALLOWED_SENDERS)
            .remove(KEY_OWNER_ID)
            .commit()
    }

    // --- Crypto Helpers ---

    fun generateRandomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun pbkdf2Hash(secret: String, saltHex: String): String {
        val saltBytes = saltHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val spec = PBEKeySpec(
            secret.toCharArray(),
            saltBytes,
            PBKDF2_ITERATIONS,
            PBKDF2_KEY_LENGTH_BITS
        )
        return try {
            val factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
            val hashBytes = factory.generateSecret(spec).encoded
            hashBytes.joinToString("") { "%02x".format(it) }
        } finally {
            spec.clearPassword()
        }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }
}
