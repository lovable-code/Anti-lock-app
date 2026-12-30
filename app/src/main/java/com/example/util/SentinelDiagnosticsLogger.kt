package com.example.util

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.example.data.AuditLogEntity
import com.example.data.SentinelDatabase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque

enum class DiagnosticCategory {
    AUTH,
    DEVICE_ID,
    ENROLLMENT,
    LOCK_STATE,
    POLICY,
    NETWORK,
    SYSTEM
}

enum class DiagnosticLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
    ANOMALY
}

data class DiagnosticLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val category: DiagnosticCategory,
    val level: DiagnosticLevel,
    val tag: String,
    val message: String,
    val details: Map<String, String> = emptyMap(),
    val deviceId: String = ""
) {
    val formattedTime: String
        get() = SentinelDiagnosticsLogger.formatEntryTime(timestamp)

    val isAnomaly: Boolean
        get() = level == DiagnosticLevel.ANOMALY || tag.contains("ANOMALY")
}

/**
 * Enterprise MDM-Grade Logging & Telemetry Diagnostic Engine for SentinelX.
 *
 * Dedicated to:
 * 1. Deep tracing of Firebase Authentication lifecycle, UIDs, and token validation.
 * 2. Unambiguous hardware fingerprinting and persistent device ID resolution.
 * 3. Step-by-step auditing of device enrollment across Room and Firestore.
 * 4. High-frequency inspection of Lock/Unlock state vectors, detecting unintended relock anomalies.
 */
object SentinelDiagnosticsLogger {

    private const val TAG_PREFIX = "SentinelTrace"
    private const val MAX_LOG_BUFFER_SIZE = 250

    private val logBuffer = ConcurrentLinkedDeque<DiagnosticLogEntry>()
    private val _liveLogs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
    val liveLogs: StateFlow<List<DiagnosticLogEntry>> = _liveLogs.asStateFlow()

    @Volatile
    private var isInitialized = false

    @Volatile
    private var lastUnlockTimestamp = 0L

    @Volatile
    private var cachedDeviceId: String? = null

    private val loggerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val entryTimeFormatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private val reportTimeFormatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
    }

    fun formatEntryTime(timestamp: Long): String {
        return entryTimeFormatter.get()?.format(Date(timestamp)) ?: timestamp.toString()
    }

    fun init(context: Context) {
        if (isInitialized) return
        synchronized(this) {
            if (isInitialized) return
            isInitialized = true
        }

        // 1. Initial Device ID and Hardware Fingerprint Probe
        val deviceId = probeAndVerifyHardwareIdentity(context)
        cachedDeviceId = deviceId

        // 2. Attach Firebase Auth Lifecycle Listener
        setupFirebaseAuthTracing(context)

        log(
            category = DiagnosticCategory.SYSTEM,
            level = DiagnosticLevel.INFO,
            tag = "ENGINE_INIT",
            message = "SentinelDiagnosticsLogger initialized for device: $deviceId",
            details = mapOf(
                "sdk" to Build.VERSION.SDK_INT.toString(),
                "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
                "isEmulator" to isRunningOnEmulator().toString()
            ),
            deviceId = deviceId,
            context = context
        )
    }

    private fun setupFirebaseAuthTracing(context: Context) {
        try {
            val auth = FirebaseAuth.getInstance()
            
            // Auth State Listener
            auth.addAuthStateListener { firebaseAuth ->
                val user: FirebaseUser? = firebaseAuth.currentUser
                if (user != null) {
                    log(
                        category = DiagnosticCategory.AUTH,
                        level = DiagnosticLevel.INFO,
                        tag = "AUTH_STATE_ACTIVE",
                        message = "Firebase Auth active session verified. UID: ${user.uid}",
                        details = mapOf(
                            "uid" to user.uid.take(8) + "…",
                            "hasEmail" to (!user.email.isNullOrBlank()).toString(),
                            "isAnonymous" to user.isAnonymous.toString(),
                            "providerId" to user.providerId,
                            "providers" to user.providerData.joinToString(",") { it.providerId }
                        ),
                        deviceId = cachedDeviceId ?: "",
                        context = context
                    )
                } else {
                    log(
                        category = DiagnosticCategory.AUTH,
                        level = DiagnosticLevel.WARN,
                        tag = "AUTH_STATE_NULL",
                        message = "No active Firebase Auth user session. Firestore cloud sync may be restricted.",
                        details = mapOf("status" to "UNAUTHENTICATED"),
                        deviceId = cachedDeviceId ?: "",
                        context = context
                    )
                }
            }

            // ID Token Listener
            auth.addIdTokenListener(FirebaseAuth.IdTokenListener { firebaseAuth ->
                val user = firebaseAuth.currentUser
                if (user != null) {
                    user.getIdToken(false).addOnCompleteListener { task ->
                        if (task.isSuccessful) {
                            val tokenResult = task.result
                            log(
                                category = DiagnosticCategory.AUTH,
                                level = DiagnosticLevel.DEBUG,
                                tag = "TOKEN_REFRESH",
                                message = "Firebase Security Token refreshed successfully.",
                                details = mapOf(
                                    "authTime" to (tokenResult?.authTimestamp ?: 0L).toString(),
                                    "expirationTime" to (tokenResult?.expirationTimestamp ?: 0L).toString(),
                                    "signInProvider" to (tokenResult?.signInProvider ?: "Unknown")
                                ),
                                deviceId = cachedDeviceId ?: "",
                                context = context
                            )
                        } else {
                            log(
                                category = DiagnosticCategory.AUTH,
                                level = DiagnosticLevel.ERROR,
                                tag = "TOKEN_REFRESH_FAIL",
                                message = "Firebase Token refresh failed: ${task.exception?.message}",
                                details = mapOf("error" to (task.exception?.javaClass?.simpleName ?: "UnknownError")),
                                deviceId = cachedDeviceId ?: "",
                                context = context
                            )
                        }
                    }
                }
            })
        } catch (e: Exception) {
            log(
                category = DiagnosticCategory.AUTH,
                level = DiagnosticLevel.ERROR,
                tag = "AUTH_LISTENER_ERR",
                message = "Failed to register Firebase Auth listeners: ${e.message}",
                deviceId = cachedDeviceId ?: "",
                context = context
            )
        }
    }

    fun probeAndVerifyHardwareIdentity(context: Context): String {
        val fingerprintResult = DeviceHardwareFingerprintGenerator.getDeviceFingerprint(context)
        val resolvedId = fingerprintResult.deviceId
        cachedDeviceId = resolvedId

        log(
            category = DiagnosticCategory.DEVICE_ID,
            level = DiagnosticLevel.INFO,
            tag = "HARDWARE_IDENTITY",
            message = "Hardware Fingerprint Verified: $resolvedId [${fingerprintResult.deviceTypeLabel}]",
            details = fingerprintResult.telemetryMap,
            deviceId = resolvedId,
            context = context
        )

        return resolvedId
    }

    fun isRunningOnEmulator(): Boolean {
        return (Build.FINGERPRINT.startsWith("generic")
                || Build.FINGERPRINT.startsWith("unknown")
                || Build.MODEL.contains("google_sdk")
                || Build.MODEL.contains("Emulator")
                || Build.MODEL.contains("Android SDK built for x86")
                || Build.MANUFACTURER.contains("Genymotion")
                || Build.HARDWARE.contains("goldfish")
                || Build.HARDWARE.contains("ranchu")
                || Build.PRODUCT.contains("sdk_google")
                || Build.PRODUCT.contains("google_sdk")
                || Build.PRODUCT.contains("sdk")
                || Build.PRODUCT.contains("sdk_x86")
                || Build.PRODUCT.contains("vbox86p")
                || Build.PRODUCT.contains("emulator")
                || Build.PRODUCT.contains("simulator"))
    }

    fun logAuthAction(
        action: String,
        status: String,
        details: Map<String, String> = emptyMap(),
        error: Throwable? = null,
        context: Context? = null
    ) {
        val level = if (error != null) DiagnosticLevel.ERROR else if (status.contains("FAIL", ignoreCase = true)) DiagnosticLevel.WARN else DiagnosticLevel.INFO
        val msg = if (error != null) "Auth action '$action' failed: ${error.message}" else "Auth action '$action' status: $status"
        log(
            category = DiagnosticCategory.AUTH,
            level = level,
            tag = "AUTH_$action".take(20).uppercase(),
            message = msg,
            details = details + (error?.let { mapOf("errorClass" to it.javaClass.simpleName, "errorMessage" to (it.message ?: "")) } ?: emptyMap()),
            deviceId = cachedDeviceId ?: "",
            context = context
        )
    }

    fun logEnrollmentStep(
        step: String,
        status: String,
        deviceId: String,
        details: Map<String, String> = emptyMap(),
        error: Throwable? = null,
        context: Context? = null
    ) {
        val level = if (error != null) DiagnosticLevel.ERROR else if (status.contains("FAIL", ignoreCase = true)) DiagnosticLevel.WARN else DiagnosticLevel.INFO
        val msg = if (error != null) "Enrollment step '$step' failed: ${error.message}" else "Enrollment step '$step' -> $status"
        log(
            category = DiagnosticCategory.ENROLLMENT,
            level = level,
            tag = "ENROLL_$step".take(20).uppercase(),
            message = msg,
            details = details + (error?.let { mapOf("errorClass" to it.javaClass.simpleName, "errorMessage" to (it.message ?: "")) } ?: emptyMap()),
            deviceId = deviceId,
            context = context
        )
    }

    /**
     * Traces all lock/unlock transitions and captures anomalous re-lock behaviors.
     */
    fun logLockStateTransition(
        context: Context,
        action: String,
        requestedBy: String,
        targetDeviceId: String,
        pinAttempt: String? = null,
        success: Boolean? = null,
        extraReason: String = ""
    ) {
        val localDeviceId = cachedDeviceId ?: targetDeviceId
        val isTargetLocal = targetDeviceId == localDeviceId

        // Extract Current Lock State Vector across all sub-systems
        val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val policyPrefs = PolicyEnforcementManager.getPrefs(context)

        val isMainActivityLockActive = com.example.MainActivity.isLockActive
        val centralLockEnforced = prefs.getBoolean("central_lock_enforced", false)
        val kioskModeEnabled = prefs.getBoolean("kiosk_mode_enabled", false)
        val remotePolicyLocked = policyPrefs.getBoolean("remote_policy_locked", false)
        val authoritativeState = policyPrefs.getString("authoritative_policy_state", "NORMAL") ?: "NORMAL"
        val timedLockRemaining = prefs.getLong("timed_lock_expire_$localDeviceId", 0L)

        val isUnlockAction = action.contains("UNLOCK", ignoreCase = true) || action == "STOP_LOST_MODE" || action == "AUTHORIZE_PIN"
        val isLockAction = !isUnlockAction && (action.contains("LOCK", ignoreCase = true) || action.contains("LOST_MODE", ignoreCase = true))

        val now = System.currentTimeMillis()
        var anomalyDetected = false
        var anomalyDescription = ""

        if (isUnlockAction && success == true) {
            lastUnlockTimestamp = now
        } else if (isLockAction && isTargetLocal) {
            val elapsedSinceUnlockMs = now - lastUnlockTimestamp
            if (lastUnlockTimestamp > 0L && elapsedSinceUnlockMs < 5000L) {
                anomalyDetected = true
                anomalyDescription = "QUICK_RELOCK_DETECTED: Lock triggered ${elapsedSinceUnlockMs}ms after Unlock authorization! Source: $requestedBy, Action: $action"
            }
        }

        val stateVectorDetails = mapOf(
            "action" to action,
            "requestedBy" to requestedBy,
            "targetDeviceId" to targetDeviceId,
            "isTargetLocal" to isTargetLocal.toString(),
            "success" to (success?.toString() ?: "N/A"),
            "extraReason" to extraReason,
            "pinLength" to (pinAttempt?.length?.toString() ?: "None"),
            "isMainActivityLockActive" to isMainActivityLockActive.toString(),
            "centralLockEnforced" to centralLockEnforced.toString(),
            "kioskModeEnabled" to kioskModeEnabled.toString(),
            "remotePolicyLocked" to remotePolicyLocked.toString(),
            "authoritativeState" to authoritativeState,
            "timedLockRemainingMs" to (if (timedLockRemaining > now) (timedLockRemaining - now).toString() else "0")
        )

        if (anomalyDetected) {
            // Log with ANOMALY level and capture caller stack trace
            val stackSummary = Thread.currentThread().stackTrace
                .drop(3)
                .take(6)
                .joinToString(" -> ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

            log(
                category = DiagnosticCategory.LOCK_STATE,
                level = DiagnosticLevel.ANOMALY,
                tag = "RELOCK_ANOMALY",
                message = "🚨 $anomalyDescription",
                details = stateVectorDetails + mapOf("callChain" to stackSummary),
                deviceId = targetDeviceId,
                context = context
            )
        } else {
            val level = if (success == false) DiagnosticLevel.WARN else DiagnosticLevel.INFO
            log(
                category = DiagnosticCategory.LOCK_STATE,
                level = level,
                tag = "LOCK_TRANSITION",
                message = "Lock State Transition [$action] by '$requestedBy'. Outcome: ${success?.let { if (it) "SUCCESS" else "REJECTED" } ?: "APPLIED"}",
                details = stateVectorDetails,
                deviceId = targetDeviceId,
                context = context
            )
        }
    }

    fun log(
        category: DiagnosticCategory,
        level: DiagnosticLevel,
        tag: String,
        message: String,
        details: Map<String, String> = emptyMap(),
        deviceId: String = "",
        context: Context? = null
    ) {
        val entry = DiagnosticLogEntry(
            category = category,
            level = level,
            tag = tag,
            message = message,
            details = details,
            deviceId = deviceId.ifEmpty { cachedDeviceId ?: "" }
        )

        // Logcat output
        val logcatTag = "$TAG_PREFIX:${category.name}:$tag"
        val formattedDetails = if (details.isNotEmpty()) " | Details: $details" else ""
        when (level) {
            DiagnosticLevel.DEBUG -> Log.d(logcatTag, "$message$formattedDetails")
            DiagnosticLevel.INFO -> Log.i(logcatTag, "$message$formattedDetails")
            DiagnosticLevel.WARN -> Log.w(logcatTag, "$message$formattedDetails")
            DiagnosticLevel.ERROR -> Log.e(logcatTag, "$message$formattedDetails")
            DiagnosticLevel.ANOMALY -> Log.e(logcatTag, "⚠️ ANOMALY ⚠️ $message$formattedDetails")
        }

        // Add to ring buffer
        logBuffer.addFirst(entry)
        while (logBuffer.size > MAX_LOG_BUFFER_SIZE) {
            logBuffer.removeLast()
        }
        _liveLogs.value = logBuffer.toList()

        // Persist to Room DB Audit Log for permanent auditing
        if (context != null && (level == DiagnosticLevel.WARN || level == DiagnosticLevel.ERROR || level == DiagnosticLevel.ANOMALY || category == DiagnosticCategory.LOCK_STATE || category == DiagnosticCategory.ENROLLMENT)) {
            loggerScope.launch {
                try {
                    val db = SentinelDatabase.getDatabase(context)
                    val auditMessage = "[${category.name}][$tag] $message" + if (details.isNotEmpty()) " (${details.entries.take(4).joinToString(", ") { "${it.key}=${it.value}" }})" else ""
                    db.sentinelDao().insertAuditLog(
                        AuditLogEntity(
                            timestamp = entry.timestamp,
                            message = auditMessage.take(400),
                            level = when (level) {
                                DiagnosticLevel.ERROR, DiagnosticLevel.ANOMALY -> "CRITICAL"
                                DiagnosticLevel.WARN -> "WARNING"
                                else -> "INFO"
                            },
                            deviceId = entry.deviceId.ifEmpty { "system" }
                        )
                    )
                } catch (e: Exception) {
                    // Ignore DB write errors during logging
                }
            }
        }
    }

    fun clearBuffer() {
        logBuffer.clear()
        _liveLogs.value = emptyList()
    }

    /**
     * Produces a comprehensive, shareable diagnostic report.
     */
    fun generateDiagnosticReport(context: Context): String {
        val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val policyPrefs = PolicyEnforcementManager.getPrefs(context)

        val deviceId = cachedDeviceId ?: probeAndVerifyHardwareIdentity(context)
        val user = try {
            FirebaseAuth.getInstance().currentUser
        } catch (e: Exception) {
            null
        }

        val isEmulator = isRunningOnEmulator()
        val hasAndroidId = try {
            !Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).isNullOrBlank()
        } catch (e: Exception) {
            false
        }
        val maskedUid = user?.uid?.let { if (it.length > 8) "${it.take(8)}…" else it } ?: "NONE (Unauthenticated)"
        val maskedEmail = user?.email?.let { email ->
            val at = email.indexOf('@')
            if (at > 1) "${email.take(2)}***${email.substring(at)}" else "***"
        } ?: "None"

        val sb = StringBuilder()
        sb.appendLine("==================================================")
        sb.appendLine("🛡️ SENTINEL-X ENTERPRISE DIAGNOSTIC AUDIT REPORT")
        sb.appendLine("Timestamp: ${reportTimeFormatter.get()?.format(Date()) ?: System.currentTimeMillis()}")
        sb.appendLine("==================================================")
        sb.appendLine()
        sb.appendLine("1. HARDWARE & DEVICE IDENTITY:")
        sb.appendLine("   - Resolved Device ID: $deviceId")
        sb.appendLine("   - Hardware Platform : ${if (isEmulator) "EMULATOR (Virtual)" else "PHYSICAL DEVICE"}")
        sb.appendLine("   - Hardware Model    : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT})")
        sb.appendLine("   - Android OS / SDK  : Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("   - Security Patch    : ${Build.VERSION.SECURITY_PATCH ?: "N/A"}")
        sb.appendLine("   - Hardware Board    : ${Build.BOARD}")
        sb.appendLine("   - ANDROID_ID Status : ${if (hasAndroidId) "PRESENT (Redacted)" else "N/A"}")
        sb.appendLine("   - Build Fingerprint : ${Build.FINGERPRINT}")
        sb.appendLine()
        sb.appendLine("2. FIREBASE AUTHENTICATION STATUS:")
        sb.appendLine("   - Authenticated UID : $maskedUid")
        sb.appendLine("   - Session Email     : $maskedEmail")
        sb.appendLine("   - Is Anonymous      : ${user?.isAnonymous ?: false}")
        sb.appendLine("   - Provider IDs      : ${user?.providerData?.joinToString { it.providerId } ?: "None"}")
        sb.appendLine()
        sb.appendLine("3. REAL-TIME LOCK STATE VECTOR:")
        sb.appendLine("   - MainActivity.isLockActive   : ${com.example.MainActivity.isLockActive}")
        sb.appendLine("   - Central Lock Enforced       : ${prefs.getBoolean("central_lock_enforced", false)}")
        sb.appendLine("   - Kiosk Mode Enabled          : ${prefs.getBoolean("kiosk_mode_enabled", false)}")
        sb.appendLine("   - Remote Policy Locked        : ${policyPrefs.getBoolean("remote_policy_locked", false)}")
        sb.appendLine("   - Authoritative Policy State  : ${policyPrefs.getString("authoritative_policy_state", "NORMAL")}")
        sb.appendLine("   - Owner Passcode Enrolled     : ${PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context)}")
        sb.appendLine()
        sb.appendLine("4. RECENT DIAGNOSTIC TRACE LOGS (${logBuffer.size} buffered):")
        logBuffer.take(30).forEach { log ->
            sb.appendLine("   [${log.formattedTime}][${log.level.name}][${log.category.name}] ${log.tag}: ${log.message}")
            if (log.details.isNotEmpty()) {
                sb.appendLine("      -> ${log.details.entries.joinToString(", ") { "${it.key}=${it.value}" }}")
            }
        }
        sb.appendLine("==================================================")
        return sb.toString()
    }
}
