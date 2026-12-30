package com.example.util

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.example.data.AuditLogEntity
import com.example.data.SentinelDatabase
import com.example.security.CommandLifecycleState
import com.example.security.CommandSignatureVerifier
import com.example.security.CommandType
import com.example.security.CommandVerificationResult
import com.example.security.SecureCredentialStore
import com.example.security.SecureStorageUnavailableException
import com.example.security.SignedCommandEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

enum class SecurityPolicyState {
    UNENROLLED,
    ENROLLED,
    NORMAL,
    LOCK_PENDING,
    LOCKED,
    UNLOCK_PENDING,
    OFFLINE_LOCKED,
    LOST,
    POLICY_ERROR
}

/**
 * Legacy-compatible command container used by internal offline channels (SMS HMAC)
 * and existing unit tests. Cloud commands MUST use [SignedCommandEnvelope] verified
 * by [CommandSignatureVerifier].
 */
data class AuthenticatedRemoteCommand(
    val commandId: String,
    val deviceId: String,
    val commandType: String,
    val issuedAt: Long = System.currentTimeMillis(),
    val expiresAt: Long = System.currentTimeMillis() + 300_000L,
    val nonce: String = "nonce-${System.currentTimeMillis()}",
    val issuer: String = "sentinel-cloud-admin",
    val signature: String = ""
)

/**
 * Authoritative Device Policy & MDM Enforcement Manager for SentinelX v2.
 *
 * Security guarantees:
 * 1. Fails closed if Android Keystore / EncryptedSharedPreferences is unavailable
 *    (never downgrades silently to plaintext SharedPreferences).
 * 2. Offline recovery tokens are CSPRNG-generated and stored ONLY as salted PBKDF2 hashes
 *    — never derived from ANDROID_ID, Build.SERIAL, or hardcoded strings.
 * 3. Cloud v2 commands are executed strictly through [executeVerifiedSignedCommand] after
 *    ECDSA P-256 signature verification, exact deviceId/ownerId match, expiry, and replay checks.
 * 4. Truthful provisioning status: clearly distinguishes DEVICE_OWNER, DEVICE_ADMIN, and NONE.
 */
object PolicyEnforcementManager {

    private const val PREFS_NAME = "sentinel_policy_state"
    private const val KEY_POLICY_STATE = "authoritative_policy_state"
    private const val KEY_LAST_COMMAND_ID = "last_processed_command_id"
    private const val KEY_REMOTE_POLICY_LOCKED = "remote_policy_locked"
    private const val KEY_ENROLLED_STATUS = "device_enrolled_status"
    private const val KEY_LAST_COMMAND_STATUS = "last_command_lifecycle_status"
    private const val KEY_POLICY_VERSION = "policy_version"
    private const val LEGACY_PREFS_NAME = "sentinel_prefs"

    private const val TAG = "PolicyEnforcementMgr"

    private val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var simulateDpmFailure: Boolean = false

    /**
     * Returns Keystore-backed encrypted preferences from [SecureCredentialStore].
     * Throws [SecureStorageUnavailableException] if unavailable (fail closed).
     */
    @Throws(SecureStorageUnavailableException::class)
    fun getPrefs(context: Context): SharedPreferences {
        return SecureCredentialStore.getEncryptedPrefs(context)
    }

    /** Clears cached encrypted prefs reference (used when tests reset state). */
    fun resetPrefsCache() {
        SecureCredentialStore.installTestPreferences(null)
    }

    fun getPolicyVersion(context: Context): Long {
        return try {
            getPrefs(context).getLong(KEY_POLICY_VERSION, 0L)
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "Encrypted store unavailable reading policy version", e)
            0L
        }
    }

    fun getCurrentPolicyState(context: Context): SecurityPolicyState {
        return try {
            val prefs = getPrefs(context)
            val stateName = prefs.getString(KEY_POLICY_STATE, SecurityPolicyState.NORMAL.name)
            SecurityPolicyState.valueOf(stateName ?: SecurityPolicyState.NORMAL.name)
        } catch (e: Exception) {
            // Report POLICY_ERROR instead of forcing LOCKED so a Keystore/storage hiccup never bricks or overheats a phone.
            Log.e(TAG, "Keystore failure reading policy state; reporting POLICY_ERROR.", e)
            SecurityPolicyState.POLICY_ERROR
        }
    }

    fun setPolicyState(context: Context, newState: SecurityPolicyState, reason: String) {
        val oldState = try {
            getCurrentPolicyState(context)
        } catch (_: Exception) {
            SecurityPolicyState.POLICY_ERROR
        }

        try {
            val prefs = getPrefs(context)
            val newVersion = prefs.getLong(KEY_POLICY_VERSION, 0L) + 1
            prefs.edit()
                .putString(KEY_POLICY_STATE, newState.name)
                .putLong(KEY_POLICY_VERSION, newVersion)
                .putBoolean(KEY_REMOTE_POLICY_LOCKED, isLockedState(newState))
                .commit()

            Log.i(TAG, "[POLICY] State transition: $oldState -> $newState ($reason) [Version: $newVersion]")
            val localDeviceId = com.example.service.DeviceAgentManager.getLocalDeviceId(context)
            SentinelDiagnosticsLogger.logLockStateTransition(
                context = context,
                action = "POLICY_${newState.name}",
                requestedBy = reason,
                targetDeviceId = localDeviceId,
                success = true,
                extraReason = "OldState: $oldState -> NewState: $newState (v$newVersion)"
            )
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "Failed persisting policy state (secure storage unavailable)", e)
        }

        policyScope.launch {
            try {
                val appContext = context.applicationContext ?: context
                val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
                dao.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "[POLICY] Policy state transition: $oldState -> $newState. Reason: $reason",
                        level = if (isLockedState(newState)) "CRITICAL" else "INFO",
                        deviceId = com.example.service.DeviceAgentManager.getLocalDeviceId(appContext)
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to log policy transition audit event", e)
            }
        }
    }

    fun isLockedState(state: SecurityPolicyState): Boolean {
        return state == SecurityPolicyState.LOCKED ||
            state == SecurityPolicyState.OFFLINE_LOCKED ||
            state == SecurityPolicyState.LOST ||
            state == SecurityPolicyState.LOCK_PENDING
    }

    fun isPolicyLocked(context: Context): Boolean {
        return isLockedState(getCurrentPolicyState(context))
    }

    fun isDeviceOwner(context: Context): Boolean = DeviceAdminHelper.isDeviceOwnerApp(context)

    fun isDpcActive(context: Context): Boolean = DeviceAdminHelper.isDeviceAdminActive(context)

    fun isLockTaskPermitted(context: Context): Boolean = DeviceAdminHelper.isLockTaskPermitted(context)

    fun getProvisioningLevelLabel(context: Context): String {
        return when {
            isDeviceOwner(context) -> "DEVICE OWNER"
            isDpcActive(context) -> "DEVICE ADMIN (LIMITED)"
            else -> "NOT PROVISIONED"
        }
    }

    fun isCurrentlyInLockTask(context: Context): Boolean {
        return try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                (activityManager?.lockTaskModeState ?: ActivityManager.LOCK_TASK_MODE_NONE) !=
                    ActivityManager.LOCK_TASK_MODE_NONE
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Truthful diagnostic map for Admin & DPC views — zero hardcoded "ONLINE" or fake claims.
     */
    fun getDpcStatusMap(context: Context): Map<String, String> {
        val isDo = isDeviceOwner(context)
        val isDpc = isDpcActive(context)
        val isLtPermitted = isLockTaskPermitted(context)
        val isLtActive = isCurrentlyInLockTask(context)
        val secureAvailable = SecureCredentialStore.isAvailable(context)
        val isEnrolled = if (secureAvailable) {
            SecureCredentialStore.getEnrollmentState(context) == "ENROLLED" ||
                getPrefs(context).getBoolean(KEY_ENROLLED_STATUS, false)
        } else {
            false
        }
        val netStatus = DeviceDiagnosticHelper.collectDiagnostics(context).networkStatus
        val isOnline = netStatus != "Offline" && netStatus != "Disconnected" && netStatus != "Unknown"
        val localPolicy = getCurrentPolicyState(context)
        val remotePolicyLocked = if (secureAvailable) {
            getPrefs(context).getBoolean(KEY_REMOTE_POLICY_LOCKED, isLockedState(localPolicy))
        } else {
            isLockedState(localPolicy)
        }
        val hasVerifyKey = secureAvailable && !SecureCredentialStore.getCommandVerifyPublicKey(context).isNullOrBlank()

        return linkedMapOf(
            "DEVICE OWNER" to if (isDo) "YES" else "NO",
            "DPC ACTIVE" to if (isDpc) "YES" else "NO",
            "PROVISIONING LEVEL" to getProvisioningLevelLabel(context),
            "LOCK TASK PERMITTED" to if (isLtPermitted || isDo) "YES" else "NO",
            "LOCK TASK ACTIVE" to if (isLtActive) "YES" else "NO",
            "ENROLLMENT" to if (isEnrolled) "ENROLLED" else "UNENROLLED",
            "KEYSTORE VAULT" to if (secureAvailable) "ENCRYPTED" else "UNAVAILABLE",
            "COMMAND VERIFY KEY" to if (hasVerifyKey) "PROVISIONED" else "MISSING",
            "NETWORK" to if (isOnline) netStatus else "OFFLINE",
            "LOCAL POLICY" to if (isLockedState(localPolicy)) "LOCKED" else localPolicy.name,
            "REMOTE POLICY" to if (remotePolicyLocked) "LOCKED" else "UNLOCKED",
            "OPERATING MODE" to if (isDo) "DEVICE OWNER MODE" else if (isDpc) "DEVICE ADMIN MODE" else "UNPRIVILEGED MODE"
        )
    }

    fun getDpcStatusSummaryText(context: Context): String {
        val map = getDpcStatusMap(context)
        return buildString {
            appendLine("=== SENTINEL-X MDM / DPC ENFORCEMENT DIAGNOSTIC ===")
            map.forEach { (k, v) -> appendLine("${k.padEnd(22)} $v") }
            append("===================================================")
        }
    }

    fun getProcessedCommandIds(context: Context): List<String> {
        return try {
            val raw = getPrefs(context).getString("processed_command_ids", "") ?: ""
            if (raw.isBlank()) emptyList() else raw.split(",").filter { it.isNotBlank() }
        } catch (_: SecureStorageUnavailableException) {
            emptyList()
        }
    }

    fun markCommandProcessed(context: Context, commandId: String) {
        if (commandId.isBlank()) return
        try {
            SecureCredentialStore.markCommandIdProcessed(context, commandId)
            val current = getProcessedCommandIds(context).toMutableList()
            current.remove(commandId)
            current.add(0, commandId)
            val trimmed = current.take(200)
            getPrefs(context).edit()
                .putString("processed_command_ids", trimmed.joinToString(","))
                .putString(KEY_LAST_COMMAND_ID, commandId)
                .commit()
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "Cannot mark command processed: secure storage unavailable", e)
        }
    }

    fun isCommandProcessed(context: Context, commandId: String): Boolean {
        if (commandId.isBlank()) return false
        return try {
            if (SecureCredentialStore.isCommandIdProcessed(context, commandId)) return true
            val lastCommandId = getPrefs(context).getString(KEY_LAST_COMMAND_ID, "")
            if (commandId == lastCommandId) return true
            getProcessedCommandIds(context).contains(commandId)
        } catch (_: SecureStorageUnavailableException) {
            // Fail closed: treat command as already seen if replay state cannot be read
            true
        }
    }

    /**
     * Authoritative DevicePolicyManager enforcement method.
     */
    fun enforceCurrentPolicy(context: Context, reason: String = "Policy enforcement cycle"): Boolean {
        if (simulateDpmFailure) {
            Log.e(TAG, "[DPM] simulateDpmFailure is set to true for verification")
            setPolicyState(context, SecurityPolicyState.POLICY_ERROR, "Simulated DPM failure")
            return false
        }
        val policyState = getCurrentPolicyState(context)
        val locked = isLockedState(policyState)
        Log.i(TAG, "[POLICY] Enforcing policy state: $policyState (isLocked=$locked). Reason: $reason")
        var dpmSuccess = true

        if (locked) {
            com.example.service.KioskService.startService(context)
            if (isDeviceOwner(context)) {
                try {
                    val p1 = DeviceAdminHelper.setLockTaskPackages(context, arrayOf(context.packageName))
                    val p2 = DeviceAdminHelper.setLockTaskFeatures(context, 0)
                    val p3 = DeviceAdminHelper.applyAntiTamperRestrictions(context)
                    DeviceAdminHelper.setUserControlDisabled(context, listOf(context.packageName))
                    DeviceAdminHelper.setDisallowCreateWindows(context, true)
                    val homeOk = DeviceAdminHelper.setTemporaryHomeLauncherEnabled(context, true)
                    val statusBarOk = DeviceAdminHelper.setStatusBarDisabled(context, true)
                    if (!homeOk || !statusBarOk) {
                        Log.w(TAG, "[DPC] Optional kiosk reinforcement partial: home=$homeOk statusBar=$statusBarOk")
                    }
                    dpmSuccess = p1 && p2 && p3
                } catch (e: Exception) {
                    Log.e(TAG, "[DPC] Error configuring Lock Task packages via DPC", e)
                    dpmSuccess = false
                }
            } else {
                dpmSuccess = DeviceAdminHelper.lockDeviceScreenNow(context)
            }

            val intent = Intent("com.example.ACTION_ENFORCE_PINNING").apply {
                putExtra("policy_state", policyState.name)
                putExtra("is_locked", true)
                setPackage(context.packageName)
            }
            context.sendBroadcast(intent)
        } else {
            com.example.service.KioskService.stopService(context)
            if (isDeviceOwner(context)) {
                try {
                    val p1 = DeviceAdminHelper.setLockTaskPackages(context, emptyArray())
                    val p2 = DeviceAdminHelper.clearUserRestrictions(context)
                    DeviceAdminHelper.setUserControlDisabled(context, emptyList())
                    DeviceAdminHelper.setDisallowCreateWindows(context, false)
                    DeviceAdminHelper.setTemporaryHomeLauncherEnabled(context, false)
                    DeviceAdminHelper.setStatusBarDisabled(context, false)
                    dpmSuccess = p1 && p2
                } catch (e: Exception) {
                    Log.e(TAG, "[DPC] Error clearing Lock Task packages", e)
                    dpmSuccess = false
                }
            }

            val intent = Intent("com.example.ACTION_UPDATE_LOCK_TASK").apply {
                putExtra("policy_state", policyState.name)
                putExtra("is_locked", false)
                setPackage(context.packageName)
            }
            context.sendBroadcast(intent)
        }

        if (!dpmSuccess) {
            setPolicyState(context, SecurityPolicyState.POLICY_ERROR, "DPM policy enforcement failed")
        }
        return dpmSuccess
    }

    /**
     * Authoritative v2 cloud command entry point.
     * Verifies ECDSA P-256 signature, target deviceId, ownerId, expiry, nonce replay,
     * and supported command type BEFORE executing any device action.
     */
    fun executeVerifiedSignedCommand(
        context: Context,
        envelope: SignedCommandEnvelope,
        expectedDeviceId: String,
        expectedOwnerId: String,
        trustedPublicKeySpki: String,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<CommandLifecycleState, String> {
        val verification = CommandSignatureVerifier.verifyEnvelope(
            envelope = envelope,
            expectedDeviceId = expectedDeviceId,
            expectedOwnerId = expectedOwnerId,
            trustedPublicKeySpki = trustedPublicKeySpki,
            nowMs = nowMs,
            isCommandIdProcessed = { isCommandProcessed(context, it) },
            isNonceProcessed = {
                try {
                    SecureCredentialStore.isNonceProcessed(context, it)
                } catch (_: SecureStorageUnavailableException) {
                    true
                }
            }
        )

        if (verification is CommandVerificationResult.Invalid) {
            Log.w(TAG, "[CRYPTO] Rejected command ${envelope.commandId}: ${verification.terminalState} (${verification.reason})")
            logSignedCommandAudit(context, envelope, verification.terminalState, verification.reason)
            return verification.terminalState to verification.reason
        }

        val valid = verification as CommandVerificationResult.Valid
        // Commit replay identifiers synchronously BEFORE executing side effects
        markCommandProcessed(context, envelope.commandId)
        try {
            SecureCredentialStore.markNonceProcessed(context, envelope.nonce)
        } catch (e: SecureStorageUnavailableException) {
            val msg = "Secure storage unavailable for replay protection"
            logSignedCommandAudit(context, envelope, CommandLifecycleState.FAILED, msg)
            return CommandLifecycleState.FAILED to msg
        }

        val result = when (valid.commandType) {
            CommandType.LOCK_DEVICE -> {
                setPolicyState(context, SecurityPolicyState.LOCKED, "Signed LOCK_DEVICE (${envelope.commandId})")
                val ok = enforceCurrentPolicy(context, "Signed LOCK_DEVICE")
                if (ok) {
                    CommandLifecycleState.SUCCEEDED to "Device locked"
                } else {
                    CommandLifecycleState.FAILED to "DPM lock enforcement failed"
                }
            }
            CommandType.UNLOCK_DEVICE -> {
                val ok = performAuthorizedLocalUnlock(context, "Signed UNLOCK_DEVICE (${envelope.commandId})")
                if (ok) {
                    CommandLifecycleState.SUCCEEDED to "Device unlocked"
                } else {
                    CommandLifecycleState.FAILED to "DPM unlock enforcement failed"
                }
            }
            CommandType.LOST_MODE -> {
                val msg = valid.payloadObject.optString("message", "This device is marked LOST by its organization.")
                val contact = valid.payloadObject.optString("contact", "")
                context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString("lost_mode_message", msg)
                    .putString("lost_mode_contact", contact)
                    .apply()
                setPolicyState(context, SecurityPolicyState.LOST, "Signed LOST_MODE (${envelope.commandId})")
                val ok = enforceCurrentPolicy(context, "Signed LOST_MODE")
                if (ok) {
                    CommandLifecycleState.SUCCEEDED to "Lost Mode enabled"
                } else {
                    CommandLifecycleState.FAILED to "DPM Lost Mode enforcement failed"
                }
            }
            CommandType.EXIT_LOST_MODE -> {
                val ok = performAuthorizedLocalUnlock(context, "Signed EXIT_LOST_MODE (${envelope.commandId})")
                if (ok) {
                    CommandLifecycleState.SUCCEEDED to "Lost Mode disabled"
                } else {
                    CommandLifecycleState.FAILED to "DPM Lost Mode exit failed"
                }
            }
            CommandType.RING_DEVICE -> {
                com.example.service.SentinelForegroundService.startAlarmSiren(context)
                CommandLifecycleState.SUCCEEDED to "Alarm siren triggered"
            }
            CommandType.STOP_RING -> {
                com.example.service.SentinelForegroundService.stopAlarmSiren(context)
                CommandLifecycleState.SUCCEEDED to "Alarm siren stopped"
            }
            CommandType.SYNC_DEVICE -> {
                com.example.service.SentinelForegroundService.startService(context)
                CommandLifecycleState.SUCCEEDED to "Telemetry sync triggered"
            }
            CommandType.UPDATE_POLICY -> {
                val disableCamera = if (valid.payloadObject.has("cameraDisabled")) {
                    valid.payloadObject.optBoolean("cameraDisabled", false)
                } else null
                val blockUninstall = if (valid.payloadObject.has("uninstallBlocked")) {
                    valid.payloadObject.optBoolean("uninstallBlocked", false)
                } else null
                var ok = true
                if (disableCamera != null) {
                    ok = ok && DeviceAdminHelper.setCameraDisabled(context, disableCamera)
                }
                if (blockUninstall != null) {
                    ok = ok && DeviceAdminHelper.setUninstallBlocked(context, context.packageName, blockUninstall)
                }
                if (ok) {
                    CommandLifecycleState.SUCCEEDED to "Policy updated"
                } else {
                    CommandLifecycleState.FAILED to "One or more DPM policy operations failed"
                }
            }
            CommandType.WIPE_DEVICE -> {
                val wiped = DeviceAdminHelper.wipeDeviceNow(context)
                if (wiped) {
                    CommandLifecycleState.SUCCEEDED to "Enterprise factory reset initiated"
                } else {
                    CommandLifecycleState.FAILED to "Remote wipe requires active Device Admin/Owner privileges"
                }
            }
            CommandType.REVOKE_DEVICE -> {
                try {
                    DeviceAdminHelper.setUserControlDisabled(context, emptyList())
                    DeviceAdminHelper.setDisallowCreateWindows(context, false)
                    DeviceAdminHelper.setTemporaryHomeLauncherEnabled(context, false)
                    DeviceAdminHelper.setStatusBarDisabled(context, false)
                    DeviceAdminHelper.clearUserRestrictions(context)
                    DeviceAdminHelper.setLockTaskPackages(context, emptyArray())
                    SecureCredentialStore.clearOnRevoke(context)
                    setPolicyState(context, SecurityPolicyState.UNENROLLED, "Signed REVOKE_DEVICE (${envelope.commandId})")
                    CommandLifecycleState.SUCCEEDED to "Device enrollment revoked"
                } catch (e: Exception) {
                    CommandLifecycleState.FAILED to "Revocation failed: ${e.message}"
                }
            }
        }

        logSignedCommandAudit(context, envelope, result.first, result.second)
        return result
    }

    /**
     * Executes an already-authenticated internal offline command (e.g., HMAC-verified SMS).
     * Never used for untrusted Firestore/FCM network payloads.
     */
    fun executeAuthenticatedCommand(
        context: Context,
        command: AuthenticatedRemoteCommand,
        scope: CoroutineScope
    ): CommandLifecycleState {
        val now = System.currentTimeMillis()
        if (isCommandProcessed(context, command.commandId)) {
            logCommandAudit(context, command, CommandLifecycleState.REJECTED, "Rejected duplicate command replay")
            return CommandLifecycleState.REJECTED
        }
        if (now > command.expiresAt) {
            logCommandAudit(context, command, CommandLifecycleState.EXPIRED, "Command expired")
            return CommandLifecycleState.EXPIRED
        }

        markCommandProcessed(context, command.commandId)
        val normalizedType = command.commandType.uppercase()
        val actionSummary = when (normalizedType) {
            "LOCK", "LOCK_DEVICE", "LOCK_COMMAND", "FORCE_LOCK" -> {
                setPolicyState(context, SecurityPolicyState.LOCK_PENDING, "Offline lock command received")
                setPolicyState(context, SecurityPolicyState.LOCKED, "Offline lock command applied")
                "LOCKED"
            }
            "UNLOCK", "UNLOCK_DEVICE", "EXIT_LOST_MODE", "STOP_LOST_MODE" -> {
                setPolicyState(context, SecurityPolicyState.UNLOCK_PENDING, "Offline unlock command received")
                setPolicyState(context, SecurityPolicyState.NORMAL, "Offline unlock command applied")
                "UNLOCKED"
            }
            "PING", "REFRESH_STATE", "SYNC_DEVICE" -> "STATE REFRESHED"
            "SYNC_POLICY" -> "POLICY SYNCHRONIZED"
            else -> {
                logCommandAudit(context, command, CommandLifecycleState.REJECTED, "Unsupported command type")
                return CommandLifecycleState.REJECTED
            }
        }

        val dpmSuccess = enforceCurrentPolicy(context, "Command execution: $normalizedType")
        if (!dpmSuccess) {
            setPolicyState(context, SecurityPolicyState.POLICY_ERROR, "DPM execution failed")
            logCommandAudit(context, command, CommandLifecycleState.FAILED, "DPM execution failed")
            return CommandLifecycleState.FAILED
        }

        try {
            getPrefs(context).edit()
                .putString(KEY_LAST_COMMAND_STATUS, "SUCCEEDED ($actionSummary)")
                .apply()
        } catch (_: SecureStorageUnavailableException) {
            // Policy already applied; log failure below.
        }
        logCommandAudit(context, command, CommandLifecycleState.SUCCEEDED, "Command applied ($actionSummary)")
        return CommandLifecycleState.SUCCEEDED
    }

    /**
     * Generates a fresh CSPRNG offline recovery token, persists only its salted PBKDF2 hash
     * in Android Keystore-backed storage, and returns the plaintext once for secure backup.
     * NEVER derived from ANDROID_ID, Build.SERIAL, or any public device property.
     */
    fun rotateOfflineRecoveryToken(context: Context): String {
        return SecureCredentialStore.generateAndStoreRecoveryToken(context)
    }

    fun hasOfflineRecoveryToken(context: Context): Boolean {
        return try {
            SecureCredentialStore.hasRecoveryToken(context)
        } catch (_: SecureStorageUnavailableException) {
            false
        }
    }

    fun hasOwnerPasscodeEnrolled(context: Context): Boolean {
        return try {
            SecureCredentialStore.hasOwnerPin(context)
        } catch (_: SecureStorageUnavailableException) {
            false
        }
    }

    fun verifyPinMatch(context: Context, enteredToken: String): Boolean {
        return try {
            SecureCredentialStore.verifyOwnerPin(context, enteredToken)
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "PIN verification failed closed: secure storage unavailable", e)
            false
        }
    }

    fun authorizeLocalUnlock(context: Context, enteredToken: String): Boolean {
        if (enteredToken.isBlank()) return false
        val isValidPasscode = verifyPinMatch(context, enteredToken)
        val isValidRecoveryToken = try {
            SecureCredentialStore.verifyRecoveryToken(context, enteredToken)
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "Recovery token verification failed closed", e)
            false
        }
        val isAuthorized = isValidPasscode || isValidRecoveryToken

        val localDeviceId = com.example.service.DeviceAgentManager.getLocalDeviceId(context)
        SentinelDiagnosticsLogger.logLockStateTransition(
            context = context,
            action = "AUTHORIZE_PIN",
            requestedBy = "Local Keypad Entry",
            targetDeviceId = localDeviceId,
            pinAttempt = "[REDACTED]",
            success = isAuthorized,
            extraReason = when {
                isValidPasscode -> "PBKDF2 PIN Verified"
                isValidRecoveryToken -> "CSPRNG Recovery Token Verified"
                else -> "Invalid credential"
            }
        )

        if (isAuthorized) {
            return performAuthorizedLocalUnlock(context, "Authorized local unlock")
        }
        return false
    }

    fun performAuthorizedLocalUnlock(context: Context, reason: String = "Authorized unlock"): Boolean {
        Log.i(TAG, "[UNLOCK] Executing performAuthorizedLocalUnlock: $reason")
        setPolicyState(context, SecurityPolicyState.NORMAL, reason)
        context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("kiosk_mode_enabled", false)
            .putBoolean("central_lock_enforced", false)
            .remove("lost_mode_message")
            .remove("lost_mode_contact")
            .apply()
        com.example.service.SentinelForegroundService.stopAlarmSiren(context)
        com.example.MainActivity.notifyUnlockSuccessful(context)
        return enforceCurrentPolicy(context, reason)
    }

    fun updateOwnerPasscode(context: Context, newPin: String) {
        SecureCredentialStore.setOwnerPin(context, newPin)
        // Scrub any legacy plaintext PIN if it still existed
        context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove("pin_hash")
            .remove("owner_passcode_hash")
            .remove("owner_passcode")
            .remove("pin_salt")
            .apply()
        Log.i(TAG, "[SECURITY] Owner PIN updated via PBKDF2-HMAC-SHA256 in encrypted vault.")
    }

    fun reconcilePolicyOnBoot(context: Context) {
        val state = getCurrentPolicyState(context)
        Log.i(TAG, "[RECOVERY] Reconciling policy after boot/restart: $state")
        val prefs = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val isManualKiosk = prefs.getBoolean("kiosk_mode_enabled", false)
        val isCentralLock = prefs.getBoolean("central_lock_enforced", false)
        if (isManualKiosk || isCentralLock || isLockedState(state)) {
            com.example.service.KioskService.startService(context)
        }
        DeviceAdminHelper.autoGrantSmsPermissions(context)
        enforceCurrentPolicy(context, "Startup policy reconciliation")
    }

    private fun logSignedCommandAudit(
        context: Context,
        envelope: SignedCommandEnvelope,
        status: CommandLifecycleState,
        detail: String
    ) {
        policyScope.launch {
            try {
                val appContext = context.applicationContext ?: context
                val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
                dao.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "[SIGNED_CMD] ${envelope.commandType} (${envelope.commandId}): $status - $detail",
                        level = if (status == CommandLifecycleState.REJECTED || status == CommandLifecycleState.FAILED) "WARNING" else "INFO",
                        deviceId = envelope.deviceId
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed writing signed command audit log", e)
            }
        }
    }

    private fun logCommandAudit(
        context: Context,
        command: AuthenticatedRemoteCommand,
        status: CommandLifecycleState,
        detail: String
    ) {
        policyScope.launch {
            try {
                val appContext = context.applicationContext ?: context
                val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
                dao.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "[OFFLINE_CMD] ${command.commandType} (${command.commandId}): $status - $detail",
                        level = if (status == CommandLifecycleState.REJECTED || status == CommandLifecycleState.FAILED) "WARNING" else "INFO",
                        deviceId = command.deviceId
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed writing command audit log", e)
            }
        }
    }

    fun getDevelopmentProvisioningInstructions(): String {
        return """
            === ANDROID ENTERPRISE DPC / DEVICE OWNER PROVISIONING ===
            NOTE: Android allows only ONE Device Owner per device, and requires
            a factory-reset / unconfigured device for Device Owner enrollment.

            Development / Lab Test (ADB on fresh device with no accounts):
            1. Install APK:
               adb install -r -g SentinelX.apk
            2. Set Device Owner:
               adb shell dpm set-device-owner com.aistudio.sentinelx.vmdqpy/com.example.receiver.SentinelDeviceAdminReceiver

            Production Enrollment:
            - QR Code provisioning during Setup Wizard (6-tap Welcome screen)
            - Android Enterprise Zero-Touch / NFC provisioning
            ==========================================================
        """.trimIndent()
    }
}
