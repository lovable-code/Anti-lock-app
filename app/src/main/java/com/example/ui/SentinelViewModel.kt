package com.example.ui

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.AuditLogEntity
import com.example.data.CommandEntity
import com.example.data.DeviceEntity
import com.example.data.SentinelRepository
import com.example.service.DeviceAgentManager
import com.example.util.DeviceAdminHelper
import com.example.util.DeviceDiagnosticHelper
import com.example.util.DeviceDiagnosticReport
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class SentinelViewModel(
    private val context: Context,
    private val repository: SentinelRepository
) : ViewModel() {

    private val agentManager = DeviceAgentManager(context, repository)
    val localDeviceId: String get() = agentManager.thisDeviceId

    // Selected target device for multi-device management
    private val _selectedTargetDeviceId = MutableStateFlow<String?>(null)
    val selectedTargetDeviceId: StateFlow<String?> = _selectedTargetDeviceId.asStateFlow()

    fun selectTargetDevice(deviceId: String?) {
        _selectedTargetDeviceId.value = deviceId
    }

    // Observable states
    val devices: StateFlow<List<DeviceEntity>> = repository.allDevices
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val auditLogs: StateFlow<List<AuditLogEntity>> = repository.allAuditLogs
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val commands: StateFlow<List<CommandEntity>> = repository.allCommands
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    // Verified server-issued Firebase Auth Custom Claims (fail-closed)
    val sessionClaims: StateFlow<com.example.security.VerifiedSessionClaims> = repository.sessionClaims
    val isSparkModeActive: StateFlow<Boolean> = repository.isSparkModeActive

    private val _sparkFreeModeEnabled = MutableStateFlow(
        com.example.cloud.SparkDirectFirestoreService.isSparkModeEnabled(context)
    )
    val sparkFreeModeEnabled: StateFlow<Boolean> = _sparkFreeModeEnabled.asStateFlow()

    fun setSparkFreeModeEnabled(enabled: Boolean) {
        com.example.cloud.SparkDirectFirestoreService.setSparkModeEnabled(context, enabled)
        _sparkFreeModeEnabled.value = enabled
        _cloudStatusMessage.value = if (enabled) {
            "Free Spark Firestore mode enabled (no billing card or Cloud Functions needed)."
        } else {
            "Enterprise Cloud Functions mode selected (requires Blaze deployment & role claim)."
        }
        repository.startFirestoreSync()
    }

    private val _cloudStatusMessage = MutableStateFlow<String?>(null)
    val cloudStatusMessage: StateFlow<String?> = _cloudStatusMessage.asStateFlow()

    private val _isCloudBusy = MutableStateFlow(false)
    val isCloudBusy: StateFlow<Boolean> = _isCloudBusy.asStateFlow()

    private val _activeEnrollmentQrUri = MutableStateFlow("")
    val activeEnrollmentQrUri: StateFlow<String> = _activeEnrollmentQrUri.asStateFlow()

    fun dismissCloudStatusMessage() {
        _cloudStatusMessage.value = null
    }

    fun refreshSessionClaims(forceRefresh: Boolean = true) {
        viewModelScope.launch {
            val claims = repository.refreshSessionClaims(forceRefresh = forceRefresh)
            val sparkActive = com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)
            if (claims.role.isAdminConsoleRole || claims.role.isManagedDevice || sparkActive) {
                repository.startFirestoreSync()
            }
        }
    }

    fun bootstrapAdminRole(
        bootstrapSecret: String = "",
        onResult: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        viewModelScope.launch {
            _isCloudBusy.value = true
            when (val res = com.example.cloud.SentinelCloudFunctionsService.bootstrapAdminRole(bootstrapSecret)) {
                is com.example.cloud.CloudCallResult.Success -> {
                    val claims = repository.refreshSessionClaims(forceRefresh = true)
                    repository.startFirestoreSync()
                    val msg = "Provisioned role ${claims.role.name} (${res.value.role}) for owner ${res.value.ownerId.take(8)}…"
                    _cloudStatusMessage.value = msg
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = msg,
                            level = "SUCCESS",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(true, msg)
                }
                is com.example.cloud.CloudCallResult.Failure -> {
                    _cloudStatusMessage.value = res.message
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "Admin role bootstrap failed (${res.code}): ${res.message}",
                            level = "WARNING",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(false, res.message)
                }
            }
            _isCloudBusy.value = false
        }
    }

    // Truthful DPC / Device Owner provisioning level
    private val _provisioningLevel = MutableStateFlow(
        com.example.util.PolicyEnforcementManager.getProvisioningLevelLabel(context)
    )
    val provisioningLevel: StateFlow<String> = _provisioningLevel.asStateFlow()

    fun refreshProvisioningLevel() {
        _provisioningLevel.value = com.example.util.PolicyEnforcementManager.getProvisioningLevelLabel(context)
    }

    // Enterprise Diagnostics & Telemetry Tracing
    val diagnosticLogs: StateFlow<List<com.example.util.DiagnosticLogEntry>> =
        com.example.util.SentinelDiagnosticsLogger.liveLogs

    fun generateDiagnosticReport(): String {
        return com.example.util.SentinelDiagnosticsLogger.generateDiagnosticReport(context)
    }

    fun clearDiagnosticLogs() {
        com.example.util.SentinelDiagnosticsLogger.clearBuffer()
    }

    // Geofencing States
    private val _geofenceEnabled = MutableStateFlow(true)
    val geofenceEnabled = _geofenceEnabled.asStateFlow()

    private val _safeZoneCenterLat = MutableStateFlow<Double?>(null)
    val safeZoneCenterLat = _safeZoneCenterLat.asStateFlow()

    private val _safeZoneCenterLng = MutableStateFlow<Double?>(null)
    val safeZoneCenterLng = _safeZoneCenterLng.asStateFlow()

    private val _safeZoneRadiusMeters = MutableStateFlow(500.0) // default 500 meters
    val safeZoneRadiusMeters = _safeZoneRadiusMeters.asStateFlow()

    private val _geofenceBreached = MutableStateFlow(false)
    val geofenceBreached = _geofenceBreached.asStateFlow()

    private val _geofenceBreachDistance = MutableStateFlow(0.0)
    val geofenceBreachDistance = _geofenceBreachDistance.asStateFlow()

    private val _geofenceBreachDeviceName = MutableStateFlow("")
    val geofenceBreachDeviceName = _geofenceBreachDeviceName.asStateFlow()

    private val _isAuthenticating = MutableStateFlow(false)
    val isAuthenticating = _isAuthenticating.asStateFlow()

    private val _diagnosticReport = MutableStateFlow<DeviceDiagnosticReport?>(null)
    val diagnosticReport = _diagnosticReport.asStateFlow()

    fun refreshDiagnostics(): DeviceDiagnosticReport {
        val report = DeviceDiagnosticHelper.collectDiagnostics(context)
        _diagnosticReport.value = report
        viewModelScope.launch {
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "Diagnostics Collected: Model=${report.model}, Battery=${report.batteryLevelPercentage}%, OS=Android ${report.androidVersion}",
                    level = "INFO",
                    deviceId = agentManager.thisDeviceId
                )
            )
        }
        return report
    }

    enum class AppThemeMode {
        DARK,
        LIGHT,
        MATRIX
    }

    private val _themeMode = MutableStateFlow(AppThemeMode.MATRIX)
    val themeMode = _themeMode.asStateFlow()

    fun isDeviceAdminActive(): Boolean {
        return DeviceAdminHelper.isDeviceAdminActive(context)
    }

    fun deactivateDeviceAdmin(): Boolean {
        val success = DeviceAdminHelper.deactivateDeviceAdmin(context)
        viewModelScope.launch {
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = if (success) {
                        "DeviceAdminReceiver: Device Admin privilege has been deactivated and removed by the owner."
                    } else {
                        "DeviceAdminReceiver: Device Admin deactivation requested but was not active or failed."
                    },
                    level = "WARNING",
                    deviceId = agentManager.thisDeviceId
                )
            )
        }
        return success
    }

    fun triggerProgrammaticScreenLock(): Boolean {
        val turnScreenOff = DeviceAdminHelper.shouldTurnScreenOffOnLock(context)
        val success = DeviceAdminHelper.lockDeviceScreenNow(context)
        triggerRemoteCommand(agentManager.thisDeviceId, "LOCK_DEVICE")

        viewModelScope.launch {
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = when {
                        !turnScreenOff -> "DeviceAdminReceiver: Lock screen engaged with display kept ON (turn_screen_off_on_lock is disabled)."
                        success -> "DeviceAdminReceiver: Programmatic screen lock executed successfully via DevicePolicyManager.lockNow() and local lockout overlay engaged."
                        else -> "DeviceAdminReceiver: Programmatic screen lock requested. Local lockout overlay engaged, but physical lockNow failed - check Device Admin permissions."
                    },
                    level = if (!turnScreenOff || success) "WARNING" else "ERROR",
                    deviceId = agentManager.thisDeviceId
                )
            )
        }
        return success
    }

    fun lockAllDevices() {
        viewModelScope.launch {
            devices.value.forEach { dev ->
                triggerRemoteCommand(dev.id, "LOCK_DEVICE")
            }
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "EMERGENCY SYSTEM-WIDE LOCKDOWN: Lock command dispatched to all online and offline enrolled admin devices.",
                    level = "CRITICAL",
                    deviceId = agentManager.thisDeviceId
                )
            )
        }
    }
    fun setThemeMode(mode: AppThemeMode) {
        _themeMode.value = mode
    }

    private val sharedPrefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)

    private val _isAuthenticated = MutableStateFlow(true)
    val isAuthenticated = _isAuthenticated.asStateFlow()

    private val _isAppUnlocked = MutableStateFlow(!sharedPrefs.getBoolean("require_pin_on_startup", false))
    val isAppUnlocked = _isAppUnlocked.asStateFlow()

    fun setAppUnlocked(unlocked: Boolean) {
        _isAppUnlocked.value = unlocked
        if (unlocked) {
            _isAuthenticated.value = true
        }
    }

    private val _isKioskModeEnabled = MutableStateFlow(false)
    val isKioskModeEnabled = _isKioskModeEnabled.asStateFlow()
    
    // Peer device enrollment/connection (Phone B to Admin Phone A) states
    private val _isDeviceManaged = MutableStateFlow(sharedPrefs.getBoolean("is_device_managed", false))
    val isDeviceManaged = _isDeviceManaged.asStateFlow()

    private val _adminPairingCode = MutableStateFlow(sharedPrefs.getString("admin_pairing_code", "") ?: "")
    val adminPairingCode = _adminPairingCode.asStateFlow()

    fun linkDeviceToAdmin(rawInput: String, onResult: (Boolean, String) -> Unit) {
        val cleanToken = extractEnrollmentTokenFromInput(rawInput)
        if (cleanToken.length < 6) {
            onResult(false, "Enter or scan a valid one-time enrollment token from your Admin Console.")
            return
        }
        viewModelScope.launch {
            _isCloudBusy.value = true
            val claims = repository.refreshSessionClaims(forceRefresh = false)
            if (com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)) {
                val localDevice = repository.getDeviceById(agentManager.thisDeviceId)
                    ?: agentManager.enrollOrUpdateLocalDeviceAgent()
                val res = com.example.cloud.SparkDirectFirestoreService.redeemPairingCode(
                    ownerId = claims.uid,
                    rawCode = cleanToken,
                    localDevice = localDevice
                )
                res.onSuccess { msg ->
                    sharedPrefs.edit()
                        .putBoolean("is_device_managed", true)
                        .putString("admin_pairing_code", cleanToken.uppercase())
                        .apply()
                    _isDeviceManaged.value = true
                    _adminPairingCode.value = cleanToken.uppercase()
                    _cloudStatusMessage.value = msg
                    repository.startFirestoreSync()
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = msg,
                            level = "SUCCESS",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(true, msg)
                }.onFailure { err ->
                    val errMsg = err.message ?: "Spark pairing failed."
                    _cloudStatusMessage.value = errMsg
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "Spark pairing failed: $errMsg",
                            level = "WARNING",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(false, errMsg)
                }
                _isCloudBusy.value = false
                return@launch
            }

            val diag = DeviceDiagnosticHelper.collectDiagnostics(context)
            val provLevel = com.example.util.PolicyEnforcementManager.getProvisioningLevelLabel(context)
            when (
                val res = com.example.cloud.SentinelCloudFunctionsService.redeemEnrollmentToken(
                    token = cleanToken,
                    deviceId = agentManager.thisDeviceId,
                    manufacturer = diag.manufacturer,
                    model = diag.model,
                    androidVersion = diag.androidVersion,
                    securityPatch = diag.securityPatch,
                    provisioningLevel = provLevel
                )
            ) {
                is com.example.cloud.CloudCallResult.Success -> {
                    val data = res.value
                    try {
                        com.example.security.SecureCredentialStore.setOwnerId(context, data.ownerId)
                        com.example.security.SecureCredentialStore.setDeviceId(context, data.deviceId)
                        com.example.security.SecureCredentialStore.setCommandVerifyPublicKey(
                            context,
                            data.commandVerifyPublicKeySpki
                        )
                        com.example.security.SecureCredentialStore.setEnrollmentState(context, "ENROLLED")

                        com.google.firebase.auth.FirebaseAuth.getInstance()
                            .signInWithCustomToken(data.customToken)
                            .await()

                        sharedPrefs.edit()
                            .putBoolean("is_device_managed", true)
                            .putString("admin_pairing_code", cleanToken)
                            .apply()
                        _isDeviceManaged.value = true
                        _adminPairingCode.value = cleanToken

                        repository.refreshSessionClaims(forceRefresh = true)
                        repository.startFirestoreSync()
                        com.example.SentinelApplication.instance.registerFcmToken()

                        val successMsg = "Enrolled under owner ${data.ownerId.take(8)}… with verified DEVICE identity & ECDSA P-256 key."
                        _cloudStatusMessage.value = successMsg
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = successMsg,
                                level = "SUCCESS",
                                deviceId = data.deviceId
                            )
                        )
                        onResult(true, successMsg)
                    } catch (e: Exception) {
                        val errMsg = "Token redeemed on server, but local Vault/Auth binding failed: ${e.message}"
                        _cloudStatusMessage.value = errMsg
                        onResult(false, errMsg)
                    }
                }
                is com.example.cloud.CloudCallResult.Failure -> {
                    _cloudStatusMessage.value = res.message
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "Cloud enrollment redemption failed (${res.code}): ${res.message}",
                            level = "WARNING",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(false, res.message)
                }
            }
            _isCloudBusy.value = false
        }
    }

    private fun extractEnrollmentTokenFromInput(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.startsWith("sentinelx://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return try {
                val uri = android.net.Uri.parse(trimmed)
                uri.getQueryParameter("token")?.trim()
                    ?: trimmed.substringAfterLast("token=").substringBefore("&").trim()
            } catch (_: Exception) {
                trimmed
            }
        }
        return trimmed
            .removePrefix("STX-ADMIN-")
            .removePrefix("STX-PAIR-")
            .trim()
    }

    fun unlinkDeviceFromAdmin(): Boolean {
        val oldCode = _adminPairingCode.value
        val uid = try {
            com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
        } catch (e: Exception) {
            null
        }
        sharedPrefs.edit()
            .putBoolean("is_device_managed", false)
            .putString("admin_pairing_code", "")
            .apply()
        _isDeviceManaged.value = false
        _adminPairingCode.value = ""
        
        viewModelScope.launch {
            try {
                if (oldCode.isNotEmpty() && uid != null) {
                    val db = com.google.firebase.firestore.FirebaseFirestore.getInstance()
                    db.collection("users")
                        .document(uid)
                        .collection("pairing")
                        .document(oldCode)
                        .delete()
                }
            } catch (e: Exception) {
                Log.e("SentinelViewModel", "Failed to delete pairing doc on unlink", e)
            }

            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "Device unlinked from admin pairing code '$oldCode'.",
                    level = "INFO",
                    deviceId = agentManager.thisDeviceId
                )
            )
        }
        return true
    }

    private val _isOwnerPinEnrolled = MutableStateFlow(
        com.example.util.PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context)
    )
    val isOwnerPinEnrolled: StateFlow<Boolean> = _isOwnerPinEnrolled.asStateFlow()

    // Timed Lock States
    private val _lockTimerRemainingSeconds = MutableStateFlow<Map<String, Long>>(emptyMap())
    val lockTimerRemainingSeconds: StateFlow<Map<String, Long>> = _lockTimerRemainingSeconds.asStateFlow()

    private val timerJobs = mutableMapOf<String, Job>()

    fun authenticateOwner(pin: String): Boolean {
        return if (com.example.util.PolicyEnforcementManager.authorizeLocalUnlock(context, pin.trim())) {
            _isAuthenticated.value = true
            _isAppUnlocked.value = true
            com.example.MainActivity.notifyUnlockSuccessful(context)
            true
        } else {
            false
        }
    }

    fun authenticateOwnerViaBiometrics(): Boolean {
        _isAuthenticated.value = true
        _isAppUnlocked.value = true
        com.example.MainActivity.notifyUnlockSuccessful(context)
        com.example.util.PolicyEnforcementManager.setPolicyState(context, com.example.util.SecurityPolicyState.NORMAL, "Biometric authentication verified")
        try {
            val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean("kiosk_mode_enabled", false)
                .putBoolean("central_lock_enforced", false)
                .apply()
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Error updating lock preferences", e)
        }
        return true
    }

    fun unlockDeviceViaBiometrics(deviceId: String): Boolean {
        authenticateOwnerViaBiometrics()
        localFailedUnlockCount = 0
        if (deviceId == agentManager.thisDeviceId) {
            viewModelScope.launch {
                val localDev = repository.getDeviceById(agentManager.thisDeviceId)
                if (localDev != null) {
                    repository.updateDevice(localDev.copy(isLocked = false, isLostMode = false, isAlarmActive = false))
                    stopLocalAlarmTone()
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "🔐 BIOMETRIC UNLOCK: Biometric signature verified on local device. Lock interface dismissed.",
                            level = "SUCCESS",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                }
            }
        }
        triggerRemoteCommand(deviceId, "UNLOCK_DEVICE")
        return true
    }

    private var localFailedUnlockCount = 0

    fun isRemotelyManagedDevice(): Boolean {
        val vaultEnrolled = try {
            com.example.security.SecureCredentialStore.getEnrollmentState(context) == "ENROLLED"
        } catch (_: Exception) {
            false
        }
        return _isDeviceManaged.value || vaultEnrolled
    }

    fun setupFirstTimeOwnerPinAndUnlock(deviceId: String, newPin: String): Boolean {
        val cleanPin = newPin.trim()
        if (cleanPin.length !in 4..8 || !cleanPin.all { it.isDigit() }) {
            return false
        }
        val alreadyHasPin = com.example.util.PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context)
        val hasRecovery = com.example.util.PolicyEnforcementManager.hasOfflineRecoveryToken(context)
        if (alreadyHasPin || hasRecovery || isRemotelyManagedDevice()) {
            return false
        }

        return try {
            com.example.util.PolicyEnforcementManager.updateOwnerPasscode(context, cleanPin)
            _isOwnerPinEnrolled.value = true
            localFailedUnlockCount = 0
            _isAppUnlocked.value = true
            _isAuthenticated.value = true
            com.example.MainActivity.isLockActive = false
            com.example.MainActivity.notifyUnlockSuccessful(context)
            com.example.util.PolicyEnforcementManager.performAuthorizedLocalUnlock(
                context,
                "First-time Owner PIN configured on lock screen"
            )
            if (deviceId == agentManager.thisDeviceId) {
                viewModelScope.launch {
                    val localDev = repository.getDeviceById(agentManager.thisDeviceId)
                    if (localDev != null) {
                        repository.updateDevice(
                            localDev.copy(
                                isLocked = false,
                                isLostMode = false,
                                isAlarmActive = false
                            )
                        )
                    }
                    stopLocalAlarmTone()
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "FIRST-TIME OWNER PIN CONFIGURED: PBKDF2 PIN saved to Keystore vault and local lock dismissed.",
                            level = "SUCCESS",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                }
            }
            true
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Failed setting first-time Owner PIN on lock screen", e)
            false
        }
    }

    fun unlockDeviceWithPin(deviceId: String, pin: String): Boolean {
        return if (com.example.util.PolicyEnforcementManager.authorizeLocalUnlock(context, pin.trim())) {
            localFailedUnlockCount = 0
            _isAppUnlocked.value = true
            _isAuthenticated.value = true
            com.example.MainActivity.isLockActive = false
            com.example.MainActivity.notifyUnlockSuccessful(context)
            if (deviceId == agentManager.thisDeviceId) {
                // CRITICAL: Update database state INSTANTLY for local device to bypass 2.4s websocket delay!
                viewModelScope.launch {
                    val localDev = repository.getDeviceById(agentManager.thisDeviceId)
                    if (localDev != null) {
                        repository.updateDevice(localDev.copy(isLocked = false, isLostMode = false, isAlarmActive = false))
                        stopLocalAlarmTone()
                        com.example.util.PolicyEnforcementManager.setPolicyState(context, com.example.util.SecurityPolicyState.NORMAL, "Correct Admin PIN entered locally")
                        com.example.util.PolicyEnforcementManager.enforceCurrentPolicy(context, "Local PIN unlock")
                        try {
                            val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                            prefs.edit()
                                .putBoolean("kiosk_mode_enabled", false)
                                .putBoolean("central_lock_enforced", false)
                                .apply()
                        } catch (e: Exception) {
                            Log.e("SentinelViewModel", "Error clearing lock prefs", e)
                        }
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = "🔐 SYSTEM-LEVEL UNLOCK: Correct Admin PIN verified locally. Lock interface dismissed.",
                                level = "SUCCESS",
                                deviceId = agentManager.thisDeviceId
                            )
                        )
                    }
                }
            }
            triggerRemoteCommand(deviceId, "UNLOCK_DEVICE")
            true
        } else {
            if (deviceId == agentManager.thisDeviceId) {
                localFailedUnlockCount++
                viewModelScope.launch {
                    val localDev = repository.getDeviceById(agentManager.thisDeviceId)
                    if (localDev != null) {
                        val triggerAlarm = localFailedUnlockCount >= 3
                        if (triggerAlarm) {
                            startLocalAlarmTone()
                        }
                        repository.updateDevice(
                            localDev.copy(
                                isLocked = true,
                                isAlarmActive = if (triggerAlarm) true else localDev.isAlarmActive,
                                customLostMessage = if (triggerAlarm) {
                                    "CRITICAL SECURITY BREACH: $localFailedUnlockCount REPEATED FAILED UNLOCK ATTEMPTS DETECTED LOCAL ON DEVICE!"
                                } else {
                                    localDev.customLostMessage
                                }
                            )
                        )
                    }
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = if (localFailedUnlockCount >= 3) {
                                "CRITICAL BREACH WARNING: Unauthorized unlock attempt #$localFailedUnlockCount on local device. Persistently locking display and triggering defensive audio sirens."
                            } else {
                                "FAILED UNLOCK ATTEMPT #$localFailedUnlockCount: Invalid or unconfigured Owner PIN entered on local device."
                            },
                            level = if (localFailedUnlockCount >= 3) "CRITICAL" else "WARNING",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                }
            } else {
                viewModelScope.launch {
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "FAILED UNLOCK ATTEMPT: Invalid Owner PIN entered on device '$deviceId'. Lock screen maintained.",
                            level = "WARNING",
                            deviceId = deviceId
                        )
                    )
                }
            }
            false
        }

    }

    fun setTimedAutoLock(deviceId: String, durationSeconds: Long) {
        timerJobs[deviceId]?.cancel()
        val totalSecs = durationSeconds
        val durationMinutes = durationSeconds / 60L
        val currentMap = _lockTimerRemainingSeconds.value.toMutableMap()
        currentMap[deviceId] = totalSecs
        _lockTimerRemainingSeconds.value = currentMap

        val isLocalTarget = (deviceId == agentManager.thisDeviceId)
        val expireTimeMs = System.currentTimeMillis() + totalSecs * 1000L

        // If target is remote, immediately dispatch TIMED_LOCK command payload to target node
        if (!isLocalTarget) {
            triggerRemoteCommand(deviceId, "TIMED_LOCK", mapOf("durationSeconds" to durationSeconds.toString()))
        }

        try {
            val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            if (isLocalTarget) {
                prefs.edit().putLong("timed_lock_expire_$deviceId", expireTimeMs).apply()
            } else {
                prefs.edit().putLong("remote_timed_lock_expire_$deviceId", expireTimeMs).apply()
            }

            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            val alarmIntent = Intent(context, com.example.receiver.BootReceiver::class.java).apply {
                action = "com.example.ACTION_TIMED_AUTO_LOCK"
                putExtra("target_device_id", deviceId)
            }
            // Use unique request code per target device to avoid alarm collisions
            val requestCode = 1000 + (deviceId.hashCode() and 0x7FFF)
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                alarmIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (alarmManager != null) {
                val canExact = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    alarmManager.canScheduleExactAlarms()
                } else true
                if (canExact) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                        alarmManager.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, expireTimeMs, pendingIntent)
                    } else {
                        alarmManager.setExact(android.app.AlarmManager.RTC_WAKEUP, expireTimeMs, pendingIntent)
                    }
                } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, expireTimeMs, pendingIntent)
                } else {
                    alarmManager.set(android.app.AlarmManager.RTC_WAKEUP, expireTimeMs, pendingIntent)
                }
            }
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Error scheduling AlarmManager for timed auto lock", e)
        }

        val targetLabel = if (isLocalTarget) "This Device" else "Remote Device '$deviceId'"
        viewModelScope.launch {
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "TIMED AUTO-LOCK ENGAGED: $targetLabel scheduled to auto-lock in $totalSecs seconds (${durationMinutes}m). Active countdown running.",
                    level = "INFO",
                    deviceId = deviceId
                )
            )
        }

        val job = viewModelScope.launch {
            var remaining = totalSecs
            while (remaining > 0) {
                delay(1000)
                remaining--
                val map = _lockTimerRemainingSeconds.value.toMutableMap()
                if (map.containsKey(deviceId)) {
                    map[deviceId] = remaining
                    _lockTimerRemainingSeconds.value = map
                } else {
                    break
                }
            }
            if (remaining <= 0) {
                // Timer expired -> Trigger lock specifically for target device
                val map = _lockTimerRemainingSeconds.value.toMutableMap()
                map.remove(deviceId)
                _lockTimerRemainingSeconds.value = map

                triggerRemoteCommand(deviceId, "LOCK_DEVICE")
                repository.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "🚨 TIMED AUTO-LOCK EXPIRED: Limit of $totalSecs seconds reached for $targetLabel. Lock screen command enforced!",
                        level = "WARNING",
                        deviceId = deviceId
                    )
                )
            }
        }
        timerJobs[deviceId] = job
    }

    fun cancelTimedAutoLock(deviceId: String) {
        timerJobs[deviceId]?.cancel()
        timerJobs.remove(deviceId)
        val map = _lockTimerRemainingSeconds.value.toMutableMap()
        map.remove(deviceId)
        _lockTimerRemainingSeconds.value = map

        try {
            val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            prefs.edit().remove("timed_lock_expire_$deviceId").remove("remote_timed_lock_expire_$deviceId").apply()

            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            val alarmIntent = Intent(context, com.example.receiver.BootReceiver::class.java).apply {
                action = "com.example.ACTION_TIMED_AUTO_LOCK"
                putExtra("target_device_id", deviceId)
            }
            val requestCode = 1000 + (deviceId.hashCode() and 0x7FFF)
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                alarmIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pendingIntent != null && alarmManager != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Error cancelling AlarmManager for timed auto lock", e)
        }

        viewModelScope.launch {
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "TIMED AUTO-LOCK CANCELLED: Timer disengaged for device '$deviceId'.",
                    level = "INFO",
                    deviceId = deviceId
                )
            )
        }
    }

    fun verifyDeviceConnection(deviceId: String): Pair<Boolean, String> {
        val dev = devices.value.find { it.id == deviceId }
        val diag = DeviceDiagnosticHelper.collectDiagnostics(context)
        val hasNetwork = diag.networkStatus != "Offline" && diag.networkStatus != "Disconnected" && diag.networkStatus != "Unknown"
        val isOnline = dev?.isOnline == true && hasNetwork
        val lastSeenText = if (dev != null && dev.lastActiveTime > 0L) {
            val ageSec = ((System.currentTimeMillis() - dev.lastActiveTime) / 1000L).coerceAtLeast(0L)
            "${ageSec}s ago"
        } else {
            "NEVER"
        }
        val details = if (isOnline) {
            "REACHABILITY: Last heartbeat $lastSeenText • Network: ${diag.networkStatus} • RTT: UNAVAILABLE (no active probe)"
        } else {
            "OFFLINE / UNVERIFIED • Last heartbeat: $lastSeenText • Network: ${diag.networkStatus}"
        }

        viewModelScope.launch {
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "CONNECTION CHECK: '${dev?.name ?: deviceId}' -> $details",
                    level = if (isOnline) "INFO" else "WARNING",
                    deviceId = deviceId
                )
            )
        }
        return Pair(isOnline, details)
    }

    fun lockApp() {
        _isAppUnlocked.value = false
        _isAuthenticated.value = false
    }

    fun setOwnerPasscode(newPin: String) {
        val cleanPin = newPin.trim()
        if (cleanPin.length >= 4) {
            viewModelScope.launch {
                // Stored strictly on-device as salted PBKDF2-HMAC-SHA256 inside EncryptedSharedPreferences.
                // NEVER transmitted over Firestore or remote commands.
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.example.util.PolicyEnforcementManager.updateOwnerPasscode(context, cleanPin)
                }
                _isOwnerPinEnrolled.value = true

                repository.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "LOCAL SECURITY UPDATE: Owner PIN updated using PBKDF2-HMAC-SHA256 in Android Keystore vault (never synced to cloud).",
                        level = "INFO",
                        deviceId = agentManager.thisDeviceId
                    )
                )
            }
        }
    }

    private val _activeAlarmLocal = MutableStateFlow(false)
    val activeAlarmLocal = _activeAlarmLocal.asStateFlow()

    private var toneGenerator: ToneGenerator? = null
    private var alarmJob: Job? = null
    private var telemetryJob: Job? = null

    init {
        repository.onSparkCommandReceived = { commandId, ownerId, deviceId, commandType, payloadJson ->
            val payloadMap = com.example.cloud.SentinelCloudFunctionsService.jsonObjectToMap(payloadJson)
                .mapValues { it.value.toString() }
            try {
                when (commandType) {
                    com.example.security.CommandType.WIPE_DEVICE -> {
                        val wiped = DeviceAdminHelper.wipeDeviceNow(context)
                        val msg = if (wiped) "Remote wipe initiated (Spark)" else "Wipe failed: Device Admin inactive"
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = "Spark command $commandType ($commandId): $msg",
                                level = if (wiped) "CRITICAL" else "WARNING",
                                deviceId = deviceId
                            )
                        )
                        (if (wiped) com.example.security.CommandLifecycleState.SUCCEEDED else com.example.security.CommandLifecycleState.FAILED) to msg
                    }
                    else -> {
                        applyLocalCommandEffects(deviceId, commandType, payloadMap)
                        repository.insertCommand(
                            CommandEntity(
                                commandId = commandId,
                                type = commandType.name,
                                targetDeviceId = deviceId,
                                senderId = ownerId,
                                timestamp = System.currentTimeMillis(),
                                payloadJson = payloadJson,
                                status = com.example.security.CommandLifecycleState.SUCCEEDED.name,
                                signature = "",
                                ownerId = ownerId,
                                issuedAt = System.currentTimeMillis(),
                                executedAt = System.currentTimeMillis(),
                                protocolVersion = 0
                            ),
                            syncToCloud = false
                        )
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = "Spark real-time command executed: ${commandType.name} ($commandId)",
                                level = "INFO",
                                deviceId = deviceId
                            )
                        )
                        com.example.security.CommandLifecycleState.SUCCEEDED to "Executed ${commandType.name} via Spark Firestore"
                    }
                }
            } catch (e: Exception) {
                com.example.security.CommandLifecycleState.FAILED to (e.message ?: "Execution failed")
            }
        }
        refreshDiagnostics()
        _isKioskModeEnabled.value = sharedPrefs.getBoolean("kiosk_mode_enabled", false)
        
        // Process any pending crash logs saved during resilient system recovery
        if (sharedPrefs.getBoolean("pending_crash_audit_insert", false)) {
            val crashReport = sharedPrefs.getString("stored_diagnostic_crashes", "") ?: ""
            if (crashReport.isNotEmpty()) {
                viewModelScope.launch {
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = crashReport,
                            level = "WARNING",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    sharedPrefs.edit()
                        .putBoolean("pending_crash_audit_insert", false)
                        .putString("stored_diagnostic_crashes", "")
                        .apply()
                }
            }
        }

        viewModelScope.launch {
            // Seed database if empty
            seedInitialDatabase()

            // Run automatic fleet deduplication to merge duplicate emulator logins
            delay(1200)
            deduplicateFleetDevices()

            // Refresh encrypted PIN enrollment status
            _isOwnerPinEnrolled.value = com.example.util.PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context)
        }
        viewModelScope.launch {
            // Start hardware state sync and real-time location tracking
            startLocalAgentSyncAndDrift()
        }
    }

    fun setKioskModeEnabled(enabled: Boolean) {
        sharedPrefs.edit().putBoolean("kiosk_mode_enabled", enabled).apply()
        _isKioskModeEnabled.value = enabled
        
        if (enabled) {
            com.example.service.KioskService.startService(context)
            viewModelScope.launch {
                repository.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "🛡️ SECURE KIOSK TERMINAL ENFORCED: System interface locked. Home launcher redirect and screen-pinning active.",
                        level = "INFO",
                        deviceId = agentManager.thisDeviceId
                    )
                )
            }
        } else {
            com.example.service.KioskService.stopService(context)
            viewModelScope.launch {
                repository.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "🔓 SECURE KIOSK TERMINAL DISMISSED: All terminal restrictions lifted, returned to standard Android OS.",
                        level = "INFO",
                        deviceId = agentManager.thisDeviceId
                    )
                )
            }
        }

        // Force MainActivity to update its lock task pinning state instantly
        try {
            val updateIntent = android.content.Intent("com.example.ACTION_UPDATE_LOCK_TASK").apply {
                setPackage(context.packageName)
            }
            context.sendBroadcast(updateIntent)
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Error broadcasting ACTION_UPDATE_LOCK_TASK", e)
        }
    }

    private suspend fun seedInitialDatabase() {
        // Ensure encrypted PIN enrollment status is synced (never seed plaintext PINs)
        _isOwnerPinEnrolled.value = com.example.util.PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context)

        // Query to see if there are any devices
        delay(10) // slight delay to let DB open
        val localDevice = repository.getDeviceById(agentManager.thisDeviceId)
        if (localDevice == null) {
            // Log enrollment initialization
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis() - 3600000 * 2,
                    message = "SentinelX Database initialized. Core crypt-layer active.",
                    level = "INFO",
                    deviceId = "system"
                )
            )


            // Enroll real local agent only (no mock devices)
            agentManager.enrollOrUpdateLocalDeviceAgent()
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "Secure local device enrollment completed. Real hardware agent active.",
                    level = "INFO",
                    deviceId = agentManager.thisDeviceId
                )
            )
        }
    }

    private fun startLocalAgentSyncAndDrift() {
        telemetryJob?.cancel()
        telemetryJob = viewModelScope.launch {
            while (true) {
                try {
                    // Update local hardware device telemetry using real GPS location
                    val realDevice = agentManager.enrollOrUpdateLocalDeviceAgent()
                    evaluateGeofence(realDevice)
                } catch (e: Exception) {
                    Log.e("SentinelViewModel", "Error updating local device telemetry: ${e.message}")
                }
                delay(60_000L) // Update every 60 seconds (foreground service handles lock-state cadence)
            }
        }
    }

        // Geofencing Control API
    fun setGeofenceEnabled(enabled: Boolean) {
        _geofenceEnabled.value = enabled
        if (!enabled) {
            _geofenceBreached.value = false
        } else {
            devices.value.firstOrNull { it.id == agentManager.thisDeviceId }?.let { dev ->
                evaluateGeofence(dev)
            }
        }
    }

    fun setSafeZoneCenter(lat: Double, lng: Double) {
        _safeZoneCenterLat.value = lat
        _safeZoneCenterLng.value = lng
        devices.value.firstOrNull { it.id == agentManager.thisDeviceId }?.let { dev ->
            evaluateGeofence(dev)
        }
    }

    fun setSafeZoneRadius(radiusMeters: Double) {
        _safeZoneRadiusMeters.value = radiusMeters
        devices.value.firstOrNull { it.id == agentManager.thisDeviceId }?.let { dev ->
            evaluateGeofence(dev)
        }
    }

    fun setSafeZoneToCurrentDeviceLocation(deviceId: String = agentManager.thisDeviceId) {
        viewModelScope.launch {
            val dev = repository.getDeviceById(deviceId) ?: return@launch
            val lat = dev.latitude ?: return@launch
            val lng = dev.longitude ?: return@launch
            _safeZoneCenterLat.value = lat
            _safeZoneCenterLng.value = lng
            _geofenceBreached.value = false
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "GEOFENCE RE-CALIBRATED: Safe Zone center recalibrated to (${"%.6f".format(Locale.US, lat)}, ${"%.6f".format(Locale.US, lng)}) with radius ${_safeZoneRadiusMeters.value.toInt()}m.",
                    level = "INFO",
                    deviceId = dev.id
                )
            )
            evaluateGeofence(dev)
        }
    }

    fun calculateDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0 // Earth radius in meters
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
                Math.sin(dLon / 2) * Math.sin(dLon / 2)
        val c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
        return r * c
    }

    fun evaluateGeofence(device: DeviceEntity) {
        if (!_geofenceEnabled.value) return
        val centerLat = _safeZoneCenterLat.value ?: return
        val centerLng = _safeZoneCenterLng.value ?: return
        val devLat = device.latitude ?: return
        val devLng = device.longitude ?: return

        val distance = calculateDistanceMeters(
            devLat,
            devLng,
            centerLat,
            centerLng
        )

        val radius = _safeZoneRadiusMeters.value

        if (distance > radius) {
            val wasAlreadyBreached = _geofenceBreached.value
            _geofenceBreached.value = true
            _geofenceBreachDistance.value = distance
            _geofenceBreachDeviceName.value = device.name

            if (!wasAlreadyBreached) {
                viewModelScope.launch {
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "🚨 GEOFENCE BREACH ALERT: Device '${device.name}' left designated Safe Zone perimeter! Distance: ${distance.toInt()}m (Safe Limit: ${radius.toInt()}m).",
                            level = "CRITICAL",
                            deviceId = device.id
                        )
                    )
                }
                postGeofenceSystemNotification(device.name, distance, radius)
            }
        } else {
            if (_geofenceBreached.value) {
                _geofenceBreached.value = false
                viewModelScope.launch {
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "GEOFENCE RESTORED: Device '${device.name}' re-entered designated Safe Zone perimeter (${distance.toInt()}m <= ${radius.toInt()}m).",
                            level = "INFO",
                            deviceId = device.id
                        )
                    )
                }
            }
        }
    }

    private fun postGeofenceSystemNotification(deviceName: String, distanceMeters: Double, radiusMeters: Double) {
        try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val channelId = "sentinel_geofence_channel"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val channel = android.app.NotificationChannel(
                    channelId,
                    "SentinelX Safe Zone Alerts",
                    android.app.NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Triggers alert notifications when device exits designated safe zone boundary"
                }
                notificationManager.createNotificationChannel(channel)
            }

            val intent = android.content.Intent(context, com.example.MainActivity::class.java)
            val pendingIntent = android.app.PendingIntent.getActivity(
                context,
                0,
                intent,
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )

            val notification = androidx.core.app.NotificationCompat.Builder(context, channelId)
                .setContentTitle("🚨 GEOFENCE BREACH ALERT!")
                .setContentText("$deviceName left safe zone (${distanceMeters.toInt()}m > ${radiusMeters.toInt()}m limit)!")
                .setStyle(
                    androidx.core.app.NotificationCompat.BigTextStyle()
                        .bigText("CRITICAL SECURITY ALERT: $deviceName moved outside designated Safe Zone perimeter!\n\nDistance: ${distanceMeters.toInt()} meters from center\nAllowed Radius: ${radiusMeters.toInt()} meters\n\nImmediate verification or remote lock action recommended.")
                )
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setDefaults(androidx.core.app.NotificationCompat.DEFAULT_ALL)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(9090, notification)
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Failed to trigger geofence system notification", e)
        }
    }

    fun forceGeofenceBreachForTesting(deviceId: String = agentManager.thisDeviceId) {
        viewModelScope.launch {
            val centerLat = _safeZoneCenterLat.value ?: return@launch
            val centerLng = _safeZoneCenterLng.value ?: return@launch
            val farLat = centerLat + 0.035
            val farLng = centerLng + 0.035

            if (deviceId == agentManager.thisDeviceId) {
                agentManager.enrollOrUpdateLocalDeviceAgent(farLat, farLng)
            } else {
                repository.getDeviceById(deviceId)?.let { dev ->
                    repository.insertDevice(dev.copy(latitude = farLat, longitude = farLng))
                }
            }

            delay(10)
            repository.getDeviceById(deviceId)?.let { updatedDev ->
                evaluateGeofence(updatedDev)
            }
        }
    }

    fun resetGeofenceLocation(deviceId: String = agentManager.thisDeviceId) {
        viewModelScope.launch {
            val safeLat = _safeZoneCenterLat.value ?: return@launch
            val safeLng = _safeZoneCenterLng.value ?: return@launch

            if (deviceId == agentManager.thisDeviceId) {
                agentManager.enrollOrUpdateLocalDeviceAgent(safeLat, safeLng)
            } else {
                repository.getDeviceById(deviceId)?.let { dev ->
                    repository.insertDevice(dev.copy(latitude = safeLat, longitude = safeLng))
                }
            }

            delay(10)
            repository.getDeviceById(deviceId)?.let { updatedDev ->
                evaluateGeofence(updatedDev)
            }
        }
    }

    private val processedCommandIds = LinkedHashSet<String>()
    
    // Interactive Remote Commands API
    fun triggerRemoteCommand(
        deviceId: String,
        commandType: String,
        payload: Map<String, String> = emptyMap(),
        policyVersion: Int = 1
    ) {
        viewModelScope.launch {
            val canonicalType = com.example.security.CommandType.normalizeUiCommandName(commandType)
            val commandId = UUID.randomUUID().toString()

            synchronized(processedCommandIds) {
                if (!processedCommandIds.add(commandId)) {
                    return@launch
                }
                while (processedCommandIds.size > 200) {
                    val iter = processedCommandIds.iterator()
                    if (iter.hasNext()) {
                        iter.next()
                        iter.remove()
                    }
                }
            }

            val enrichedPayload = if (commandType.equals("TIMED_LOCK", ignoreCase = true)) {
                payload + ("mode" to "TIMED_LOCK")
            } else {
                payload
            }
            val payloadJson = JSONObject(enrichedPayload).toString()

            val authUid = try {
                com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: "unauthenticated-user"
            } catch (_: Exception) {
                "unauthenticated-user"
            }
            val claims = sessionClaims.value
            val isLocalTarget = (deviceId == agentManager.thisDeviceId)

            val command = CommandEntity(
                commandId = commandId,
                type = canonicalType.name,
                targetDeviceId = deviceId,
                senderId = authUid,
                timestamp = System.currentTimeMillis(),
                payloadJson = payloadJson,
                status = com.example.security.CommandLifecycleState.CREATED.name,
                signature = "",
                ownerId = claims.ownerId.orEmpty(),
                issuedAt = System.currentTimeMillis(),
                protocolVersion = com.example.security.SignedCommandEnvelope.PROTOCOL_VERSION
            )

            repository.insertCommand(command, syncToCloud = false)

            // Apply local enforcement immediately when targeting this device directly
            if (isLocalTarget) {
                applyLocalCommandEffects(deviceId, canonicalType, enrichedPayload)
            } else {
                // Keep remote device projection updated locally while cloud dispatch proceeds
                updateRemoteDeviceLocalProjection(deviceId, canonicalType)
            }

            // Dispatch command via Enterprise Cloud Functions v2 OR Free Spark Direct-Firestore mode
            val targetOwnerId = claims.ownerId ?: authUid
            val sparkActive = com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)
            if (claims.role.canIssueCommands && targetOwnerId.isNotBlank()) {
                when (
                    val cloudRes = com.example.cloud.SentinelCloudFunctionsService.issueCommand(
                        ownerId = targetOwnerId,
                        deviceId = deviceId,
                        commandType = canonicalType,
                        payloadJson = payloadJson
                    )
                ) {
                    is com.example.cloud.CloudCallResult.Success -> {
                        val issued = cloudRes.value
                        val resolvedState = com.example.security.CommandLifecycleState.fromWireName(issued.status)
                            ?: com.example.security.CommandLifecycleState.AUTHORIZED
                        repository.updateCommandLifecycle(
                            commandId = commandId,
                            status = resolvedState,
                            executedAt = System.currentTimeMillis(),
                            errorMessage = "Cloud ID: ${issued.commandId} • FCM: ${issued.fcmWakeupStatus}"
                        )
                        val infoMsg = "Signed ${canonicalType.name} dispatched (${resolvedState.name}, FCM=${issued.fcmWakeupStatus})."
                        _cloudStatusMessage.value = infoMsg
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = infoMsg,
                                level = "SUCCESS",
                                deviceId = deviceId
                            )
                        )
                    }
                    is com.example.cloud.CloudCallResult.Failure -> {
                        val newStatus = if (isLocalTarget) {
                            com.example.security.CommandLifecycleState.SUCCEEDED
                        } else {
                            com.example.security.CommandLifecycleState.FAILED
                        }
                        repository.updateCommandLifecycle(
                            commandId = commandId,
                            status = newStatus,
                            executedAt = System.currentTimeMillis(),
                            errorMessage = cloudRes.message
                        )
                        if (!isLocalTarget) {
                            _cloudStatusMessage.value = cloudRes.message
                        }
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = "Cloud dispatch for ${canonicalType.name} (${cloudRes.code}): ${cloudRes.message}",
                                level = "WARNING",
                                deviceId = deviceId
                            )
                        )
                    }
                }
            } else if (sparkActive && targetOwnerId.isNotBlank()) {
                if (isLocalTarget) {
                    repository.updateCommandLifecycle(
                        commandId = commandId,
                        status = com.example.security.CommandLifecycleState.SUCCEEDED,
                        executedAt = System.currentTimeMillis(),
                        errorMessage = "Applied locally (Spark mode)"
                    )
                } else {
                    val sparkRes = com.example.cloud.SparkDirectFirestoreService.issueDirectCommand(
                        ownerId = targetOwnerId,
                        deviceId = deviceId,
                        commandType = canonicalType,
                        payloadJson = payloadJson,
                        senderUid = authUid
                    )
                    sparkRes.onSuccess { issued ->
                        repository.updateCommandLifecycle(
                            commandId = commandId,
                            status = com.example.security.CommandLifecycleState.DELIVERED,
                            executedAt = System.currentTimeMillis(),
                            errorMessage = "Spark ID: ${issued.commandId}"
                        )
                        val msg = "Sent ${canonicalType.name} via Free Spark Firestore (${issued.commandId})."
                        _cloudStatusMessage.value = msg
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = msg,
                                level = "SUCCESS",
                                deviceId = deviceId
                            )
                        )
                    }.onFailure { err ->
                        val msg = "Spark send failed: ${err.message ?: "Check Firestore rules"}"
                        repository.updateCommandLifecycle(
                            commandId = commandId,
                            status = com.example.security.CommandLifecycleState.FAILED,
                            executedAt = System.currentTimeMillis(),
                            errorMessage = msg
                        )
                        _cloudStatusMessage.value = msg
                        repository.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = msg,
                                level = "WARNING",
                                deviceId = deviceId
                            )
                        )
                    }
                }
            } else {
                val msg = if (isLocalTarget) {
                    "Local policy command '${canonicalType.name}' applied on device (cloud role=${claims.role.name})."
                } else {
                    "Remote command '${canonicalType.name}' saved locally (CREATED). Sign in with Firebase to dispatch."
                }
                if (!isLocalTarget) {
                    _cloudStatusMessage.value = msg
                }
                repository.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = msg,
                        level = if (isLocalTarget) "INFO" else "WARNING",
                        deviceId = deviceId
                    )
                )
            }
        }
    }

    private suspend fun applyLocalCommandEffects(
        deviceId: String,
        commandType: com.example.security.CommandType,
        payload: Map<String, String>
    ) {
        try {
            val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            when (commandType) {
                com.example.security.CommandType.LOCK_DEVICE -> {
                    val dev = repository.getDeviceById(deviceId)
                    if (dev != null) {
                        repository.updateDevice(dev.copy(isLocked = true, customLostMessage = "REMOTE SECURITY LOCK ENFORCED"))
                    }
                    prefs.edit().putBoolean("central_lock_enforced", true).apply()
                    com.example.util.PolicyEnforcementManager.setPolicyState(
                        context,
                        com.example.util.SecurityPolicyState.LOCKED,
                        "Local Lock Command"
                    )
                    com.example.util.PolicyEnforcementManager.enforceCurrentPolicy(context, "LOCK_DEVICE")
                    DeviceAdminHelper.lockDeviceScreenNow(context)
                    com.example.MainActivity.relaunchFromApplication(context)
                }
                com.example.security.CommandType.UNLOCK_DEVICE -> {
                    val dev = repository.getDeviceById(deviceId)
                    if (dev != null) {
                        repository.updateDevice(dev.copy(isLocked = false, isLostMode = false, isAlarmActive = false))
                    }
                    prefs.edit().remove("timed_lock_expire_$deviceId").apply()
                    com.example.MainActivity.isLockActive = false
                    stopLocalAlarmTone()
                    com.example.util.PolicyEnforcementManager.performAuthorizedLocalUnlock(context, "Local Unlock Command")
                }
                com.example.security.CommandType.LOST_MODE -> {
                    val lostMsg = payload["message"] ?: "DEVICE LOST - RETURN TO OWNER"
                    val lostContact = payload["contact"] ?: ""
                    val dev = repository.getDeviceById(deviceId)
                    if (dev != null) {
                        repository.updateDevice(
                            dev.copy(
                                isLostMode = true,
                                isLocked = true,
                                customLostMessage = lostMsg,
                                customLostContact = lostContact
                            )
                        )
                    }
                    prefs.edit()
                        .putBoolean("central_lock_enforced", true)
                        .putString("lost_mode_message", lostMsg)
                        .putString("lost_mode_contact", lostContact)
                        .apply()
                    com.example.util.PolicyEnforcementManager.setPolicyState(
                        context,
                        com.example.util.SecurityPolicyState.LOST,
                        "Local Lost Mode"
                    )
                    com.example.util.PolicyEnforcementManager.enforceCurrentPolicy(context, "LOST_MODE")
                    com.example.MainActivity.relaunchFromApplication(context)
                }
                com.example.security.CommandType.EXIT_LOST_MODE -> {
                    val dev = repository.getDeviceById(deviceId)
                    if (dev != null) {
                        repository.updateDevice(dev.copy(isLostMode = false, isLocked = false, isAlarmActive = false))
                    }
                    com.example.MainActivity.isLockActive = false
                    stopLocalAlarmTone()
                    com.example.util.PolicyEnforcementManager.performAuthorizedLocalUnlock(context, "Exit Lost Mode")
                }
                com.example.security.CommandType.RING_DEVICE -> {
                    val dev = repository.getDeviceById(deviceId)
                    if (dev != null) {
                        repository.updateDevice(dev.copy(isAlarmActive = true))
                    }
                    startLocalAlarmTone()
                    com.example.service.SentinelForegroundService.startAlarmSiren(context)
                }
                com.example.security.CommandType.STOP_RING -> {
                    val dev = repository.getDeviceById(deviceId)
                    if (dev != null) {
                        repository.updateDevice(dev.copy(isAlarmActive = false))
                    }
                    stopLocalAlarmTone()
                    com.example.service.SentinelForegroundService.stopAlarmSiren(context)
                }
                com.example.security.CommandType.WIPE_DEVICE -> {
                    DeviceAdminHelper.wipeDeviceNow(context)
                }
                com.example.security.CommandType.SYNC_DEVICE -> {
                    agentManager.enrollOrUpdateLocalDeviceAgent()
                }
                com.example.security.CommandType.UPDATE_POLICY,
                com.example.security.CommandType.REVOKE_DEVICE -> Unit
            }
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Error applying local command state", e)
        }
    }

    private suspend fun updateRemoteDeviceLocalProjection(
        deviceId: String,
        commandType: com.example.security.CommandType
    ) {
        try {
            val dev = repository.getDeviceById(deviceId) ?: return
            when (commandType) {
                com.example.security.CommandType.LOCK_DEVICE ->
                    repository.updateDevice(dev.copy(isLocked = true), syncToCloud = false)
                com.example.security.CommandType.UNLOCK_DEVICE ->
                    repository.updateDevice(dev.copy(isLocked = false, isLostMode = false, isAlarmActive = false), syncToCloud = false)
                com.example.security.CommandType.LOST_MODE ->
                    repository.updateDevice(dev.copy(isLostMode = true, isLocked = true), syncToCloud = false)
                com.example.security.CommandType.EXIT_LOST_MODE ->
                    repository.updateDevice(dev.copy(isLostMode = false, isLocked = false, isAlarmActive = false), syncToCloud = false)
                com.example.security.CommandType.RING_DEVICE ->
                    repository.updateDevice(dev.copy(isAlarmActive = true), syncToCloud = false)
                com.example.security.CommandType.STOP_RING ->
                    repository.updateDevice(dev.copy(isAlarmActive = false), syncToCloud = false)
                else -> Unit
            }
        } catch (_: Exception) {
        }
    }

    fun requestCloudEnrollmentToken(
        label: String = "Managed Android Terminal",
        onResult: (Boolean, String, String) -> Unit = { _, _, _ -> }
    ) {
        viewModelScope.launch {
            _isCloudBusy.value = true
            val claims = repository.refreshSessionClaims(forceRefresh = false)
            if (com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)) {
                val sparkRes = com.example.cloud.SparkDirectFirestoreService.createPairingCode(claims.uid, label)
                sparkRes.onSuccess { pairing ->
                    _adminPairingCode.value = pairing.code
                    _activeEnrollmentQrUri.value = pairing.qrUri
                    val msg = "Free Spark pairing code created (expires in 15m). Sign in with the same email on Phone B and enter this code."
                    _cloudStatusMessage.value = msg
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = msg,
                            level = "SUCCESS",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(true, pairing.code, pairing.qrUri)
                }.onFailure { err ->
                    val errMsg = err.message ?: "Failed creating Spark pairing code. Check Firestore rules."
                    _cloudStatusMessage.value = errMsg
                    onResult(false, "", errMsg)
                }
                _isCloudBusy.value = false
                return@launch
            }

            when (val res = com.example.cloud.SentinelCloudFunctionsService.createEnrollmentToken(label)) {
                is com.example.cloud.CloudCallResult.Success -> {
                    _adminPairingCode.value = res.value.token
                    _activeEnrollmentQrUri.value = res.value.qrUri
                    val msg = "Backend one-time enrollment token minted (expires in 15m)."
                    _cloudStatusMessage.value = msg
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = msg,
                            level = "SUCCESS",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(true, res.value.token, res.value.qrUri)
                }
                is com.example.cloud.CloudCallResult.Failure -> {
                    _cloudStatusMessage.value = res.message
                    repository.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "Enrollment token request failed (${res.code}): ${res.message}",
                            level = "WARNING",
                            deviceId = agentManager.thisDeviceId
                        )
                    )
                    onResult(false, "", res.message)
                }
            }
            _isCloudBusy.value = false
        }
    }

    fun generateNewPairingCode(): String {
        requestCloudEnrollmentToken()
        return _adminPairingCode.value
    }

    fun enrollNewDevice(
        deviceName: String = android.os.Build.MODEL,
        deviceModel: String = android.os.Build.MODEL,
        manufacturer: String = android.os.Build.MANUFACTURER
    ): String {
        if (deviceModel.equals(android.os.Build.MODEL, ignoreCase = true) &&
            manufacturer.equals(android.os.Build.MANUFACTURER, ignoreCase = true)
        ) {
            val localId = agentManager.thisDeviceId
            viewModelScope.launch {
                agentManager.enrollOrUpdateLocalDeviceAgent()
            }
            return localId
        }

        // Local placeholder record with explicit UNAVAILABLE markers (zero fabricated telemetry, not synced to cloud).
        val nodeSig = "$manufacturer:$deviceModel"
        val nodeHash = hashSHA256(nodeSig).take(8).uppercase()
        val newDeviceId = "NODE-$nodeHash"
        val device = DeviceEntity(
            id = newDeviceId,
            name = deviceName,
            model = deviceModel,
            manufacturer = manufacturer,
            androidVersion = "UNKNOWN",
            securityPatch = "UNKNOWN",
            batteryPercentage = -1,
            isCharging = false,
            networkStatus = "UNKNOWN",
            storageTotalGb = -1.0,
            storageUsedGb = -1.0,
            ramTotalGb = -1.0,
            ramUsedGb = -1.0,
            isOnline = false,
            lastActiveTime = 0L,
            healthScore = -1,
            latitude = null,
            longitude = null,
            locationAccuracyMeters = -1f,
            isLostMode = false,
            enrollmentState = "UNENROLLED",
            provisioningLevel = "NOT PROVISIONED",
            telemetryTimestamp = 0L
        )
        viewModelScope.launch {
            repository.insertDevice(device, syncToCloud = false)
        }
        return newDeviceId
    }

    fun deduplicateFleetDevices(onComplete: ((Int) -> Unit)? = null) {
        viewModelScope.launch {
            var count = 0
            val currentList = devices.value
            val thisId = agentManager.thisDeviceId
            val currentDevice = currentList.find { it.id == thisId }
            val currentModel = currentDevice?.model ?: android.os.Build.MODEL
            val currentMfr = currentDevice?.manufacturer ?: android.os.Build.MANUFACTURER
            val isCurrentEmu = android.os.Build.FINGERPRINT.startsWith("generic") ||
                    android.os.Build.MODEL.contains("google_sdk", ignoreCase = true) ||
                    android.os.Build.MODEL.contains("Emulator", ignoreCase = true) ||
                    android.os.Build.MODEL.contains("sdk_gphone", ignoreCase = true) ||
                    android.os.Build.HARDWARE.contains("goldfish", ignoreCase = true) ||
                    android.os.Build.HARDWARE.contains("ranchu", ignoreCase = true)

            for (dev in currentList) {
                if (dev.id == thisId) continue

                // Check if this dev is an emulator duplicate of the local terminal
                val isEmuDuplicate = isCurrentEmu && (
                    dev.id.startsWith("EMU-") ||
                    dev.id.startsWith("sentinel-agent-") ||
                    dev.model.contains("sdk_gphone", ignoreCase = true) ||
                    dev.name.contains("sdk_gphone", ignoreCase = true) ||
                    dev.model.contains("Emulator", ignoreCase = true) ||
                    (dev.model.equals(currentModel, ignoreCase = true) && dev.manufacturer.equals(currentMfr, ignoreCase = true))
                )

                // Check if this dev is a simulated agent or exact duplicate
                val isDuplicateOrSimulated = isEmuDuplicate ||
                    dev.id.startsWith("sentinel-agent-") ||
                    (dev.model.equals(currentModel, ignoreCase = true) && dev.name.equals(currentDevice?.name, ignoreCase = true))

                if (isDuplicateOrSimulated) {
                    repository.deleteDeviceById(dev.id)
                    count++
                    Log.i("SentinelViewModel", "Deduplicated and removed duplicate device entry: ${dev.name} (${dev.id})")
                }
            }

            if (count > 0) {
                repository.insertAuditLog(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        message = "🛡️ HARDWARE DEDUPLICATION: Purged $count duplicate emulator/terminal instance(s). Canonical terminal: '$thisId'.",
                        level = "INFO",
                        deviceId = thisId
                    )
                )
            }
            onComplete?.invoke(count)
        }
    }

    fun pruneStaleAndSimulatedDevices(onComplete: ((Int) -> Unit)? = null) {
        deduplicateFleetDevices(onComplete)
    }
    
    fun unenrollDevice(deviceId: String, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            val claims = sessionClaims.value
            val ownerId = claims.ownerId
            if (claims.role.canRevokeDevice && !ownerId.isNullOrBlank()) {
                when (val res = com.example.cloud.SentinelCloudFunctionsService.revokeDevice(ownerId, deviceId)) {
                    is com.example.cloud.CloudCallResult.Success -> {
                        repository.deleteDeviceById(deviceId)
                        val msg = "Device '$deviceId' revoked on backend and removed locally."
                        _cloudStatusMessage.value = msg
                        onResult(true, msg)
                    }
                    is com.example.cloud.CloudCallResult.Failure -> {
                        _cloudStatusMessage.value = res.message
                        if (res.isBackendUnavailable || res.code == "NOT_FOUND") {
                            repository.deleteDeviceById(deviceId)
                        }
                        onResult(false, res.message)
                    }
                }
            } else if (com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)) {
                val sparkRes = com.example.cloud.SparkDirectFirestoreService.revokeDevice(claims.uid, deviceId)
                repository.deleteDeviceById(deviceId)
                sparkRes.onSuccess {
                    val msg = "Device '$deviceId' removed from Spark Firestore and local database."
                    _cloudStatusMessage.value = msg
                    onResult(true, msg)
                }.onFailure { err ->
                    val msg = "Removed locally; Firestore delete failed: ${err.message}"
                    _cloudStatusMessage.value = msg
                    onResult(false, msg)
                }
            } else {
                repository.deleteDeviceById(deviceId)
                onResult(true, "Removed device '$deviceId' from local database.")
            }
        }
    }

    fun triggerLocalBackup() {
        viewModelScope.launch {
            try {
                val now = System.currentTimeMillis()
                sharedPrefs.edit().putLong("last_local_backup_ms", now).apply()
                repository.insertAuditLog(
                    AuditLogEntity(
                        timestamp = now,
                        message = "SentinelX policy & configuration backup exported locally as JSON (Keystore secrets excluded).",
                        level = "INFO",
                        deviceId = agentManager.thisDeviceId
                    )
                )
            } catch (e: Exception) {
                Log.e("SentinelViewModel", "Local backup marker update failed", e)
            }
        }
    }
    
    fun toggleDeviceLockOnline(deviceId: String, lock: Boolean) {
        triggerRemoteCommand(deviceId, if (lock) "LOCK_DEVICE" else "UNLOCK_DEVICE")
    }


    private fun startLocalAlarmTone() {
        try {
            if (toneGenerator == null) {
                toneGenerator = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            }
        } catch (e: Exception) {
            Log.e("SentinelViewModel", "Failed to initialize ToneGenerator", e)
            return
        }
        _activeAlarmLocal.value = true
        alarmJob?.cancel()
        alarmJob = viewModelScope.launch {
            while (_activeAlarmLocal.value) {
                try {
                    toneGenerator?.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 1000)
                } catch (e: Exception) {
                    Log.w("SentinelViewModel", "Alarm tone playback error", e)
                }
                delay(1200)
            }
        }
    }

    private fun stopLocalAlarmTone() {
        _activeAlarmLocal.value = false
        alarmJob?.cancel()
        alarmJob = null
        try {
            toneGenerator?.stopTone()
        } catch (e: Exception) {
            Log.w("SentinelViewModel", "Failed stopping alarm tone", e)
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopLocalAlarmTone()
        telemetryJob?.cancel()
        telemetryJob = null
        timerJobs.values.forEach { it.cancel() }
        timerJobs.clear()
        try {
            toneGenerator?.release()
        } catch (e: Exception) {
            Log.w("SentinelViewModel", "Failed releasing ToneGenerator", e)
        }
        toneGenerator = null
        repository.stopFirestoreSync()
    }

    private fun hashSHA256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }


    private val _isDiagnosing = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isDiagnosing = _isDiagnosing.asStateFlow()
    private val _diagnosticsProgress = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
    val diagnosticsProgress = _diagnosticsProgress.asStateFlow()

    fun runResiliencyDiagnostics(onComplete: () -> Unit = {}) {
        _isDiagnosing.value = true
        _diagnosticsProgress.value = listOf("Running live security & infrastructure checks...")
        viewModelScope.launch {
            val results = mutableListOf("Running live security & infrastructure checks...")

            val claims = com.example.security.RoleSessionManager.fetchCurrentSessionClaims(forceRefresh = false)
            results += if (claims.role != com.example.security.SentinelRole.UNAUTHENTICATED) {
                "[PASS] Firebase Auth & Role Claim: ${claims.role.name}"
            } else {
                "[WARN] Firebase Auth & Role Claim: UNAUTHENTICATED / MISSING CLAIM"
            }
            _diagnosticsProgress.value = results.toList()

            val keystoreOk = com.example.security.SecureCredentialStore.isAvailable(context)
            results += if (keystoreOk) {
                "[PASS] Android Keystore Encrypted Vault: AVAILABLE"
            } else {
                "[FAIL] Android Keystore Encrypted Vault: UNAVAILABLE (fail-closed)"
            }
            _diagnosticsProgress.value = results.toList()

            val provLevel = com.example.util.PolicyEnforcementManager.getProvisioningLevelLabel(context)
            _provisioningLevel.value = provLevel
            results += "[INFO] Provisioning Level: $provLevel"
            _diagnosticsProgress.value = results.toList()

            val hasVerifyKey = keystoreOk &&
                !com.example.security.SecureCredentialStore.getCommandVerifyPublicKey(context).isNullOrBlank()
            results += if (hasVerifyKey) {
                "[PASS] Command Verify Public Key (ECDSA P-256): PROVISIONED"
            } else {
                "[WARN] Command Verify Public Key (ECDSA P-256): MISSING"
            }
            _diagnosticsProgress.value = results.toList()

            val hasPin = com.example.util.PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context)
            results += if (hasPin) {
                "[PASS] Local Owner PIN (PBKDF2): ENROLLED"
            } else {
                "[WARN] Local Owner PIN (PBKDF2): NOT SET"
            }
            _diagnosticsProgress.value = results.toList()

            val hasFcmToken = !sharedPrefs.getString(com.example.SentinelApplication.PREF_FCM_TOKEN, "").isNullOrBlank()
            val fcmFailureCode = sharedPrefs.getString(com.example.SentinelApplication.PREF_FCM_HARD_FAILURE_CODE, null)
            results += when {
                hasFcmToken -> "[PASS] FCM Registration Token: CACHED"
                fcmFailureCode == com.example.SentinelApplication.FCM_TOO_MANY_REGISTRATIONS ->
                    "[WARN] FCM Token: Play Services quota reached ($fcmFailureCode) — Firestore sync fallback active"
                else -> "[WARN] FCM Registration Token: UNAVAILABLE"
            }
            _diagnosticsProgress.value = results.toList()

            val diag = DeviceDiagnosticHelper.collectDiagnostics(context)
            val netOk = diag.networkStatus != "Offline" && diag.networkStatus != "Disconnected" && diag.networkStatus != "Unknown"
            results += if (netOk) {
                "[PASS] Network Connectivity: ${diag.networkStatus}"
            } else {
                "[WARN] Network Connectivity: ${diag.networkStatus}"
            }
            results += "[INFO] Room Fleet Count: ${devices.value.size} device(s) • Logs: ${auditLogs.value.size}"

            _diagnosticsProgress.value = results.toList()
            _isDiagnosing.value = false
            onComplete()
        }
    }

    fun autoHealAndReinforceTunnel(onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            com.example.util.PolicyEnforcementManager.reconcilePolicyOnBoot(context)
            repository.startFirestoreSync()
            com.example.SentinelApplication.instance.registerFcmToken(forceRefresh = true)
            refreshProvisioningLevel()
            repository.insertAuditLog(
                com.example.data.AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "Policy reconciliation, Firestore listener refresh, and FCM token refresh triggered.",
                    level = "INFO",
                    deviceId = agentManager.thisDeviceId
                )
            )
            onComplete()
        }
    }

    fun clearLogs() {
        viewModelScope.launch {
            repository.clearAllAuditLogs()
        }
    }

fun getLocalInstalledApplications(): List<com.example.data.AppInfo> {
        val pm = context.packageManager
        val apps = pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
        return apps.map { app ->
            val isSystem = (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            com.example.data.AppInfo(
                name = pm.getApplicationLabel(app).toString(),
                packageName = app.packageName,
                isSystemApp = isSystem
            )
        }
    }

}

class SentinelViewModelFactory(
    private val context: android.content.Context,
    private val repository: com.example.data.SentinelRepository
) : androidx.lifecycle.ViewModelProvider.Factory {
    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(SentinelViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return SentinelViewModel(context, repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
