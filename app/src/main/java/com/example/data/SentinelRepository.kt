package com.example.data

import android.content.Context
import android.util.Log
import com.example.SentinelApplication
import com.example.security.CommandLifecycleState
import com.example.security.RoleSessionManager
import com.example.security.SentinelRole
import com.example.security.VerifiedSessionClaims
import com.example.service.DeviceAgentManager
import com.example.util.DiagnosticCategory
import com.example.util.DiagnosticLevel
import com.example.util.PolicyEnforcementManager
import com.example.util.SentinelDiagnosticsLogger
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Authoritative local Room + role-scoped Cloud Firestore repository for SentinelX v2.
 *
 * Security invariants enforced here:
 * - Strict role-scoped listeners: a DEVICE identity listens ONLY to its own device document;
 *   an Admin console role listens to `/users/{ownerId}/devices`.
 * - NEVER reads, caches, or writes plaintext `smsSecret`, `pin`, `password`, `privateKey`,
 *   or `recoveryToken` fields to Firestore.
 * - NEVER fabricates telemetry values (uses `-1`, `-1.0`, `-1f`, `"UNKNOWN"` when absent).
 * - NEVER directly creates/signs/deletes remote commands or audit logs in Firestore
 *   (those are backend Admin SDK responsibilities enforced by `firestore.rules`).
 * - Single authoritative listener set to avoid duplicate Firestore subscriptions.
 */
class SentinelRepository(
    private val dao: SentinelDao,
    private val context: Context = SentinelApplication.instance,
    autoStartSync: Boolean = true
) {

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val snapshotListeners = mutableListOf<ListenerRegistration>()
    private var authStateListener: FirebaseAuth.AuthStateListener? = null

    @Volatile
    private var isStopped = false

    @Volatile
    private var activeSessionUid: String? = null

    private val _sessionClaims = MutableStateFlow(
        VerifiedSessionClaims(uid = "", role = SentinelRole.UNAUTHENTICATED)
    )
    val sessionClaims: StateFlow<VerifiedSessionClaims> = _sessionClaims.asStateFlow()

    private val _isSparkModeActive = MutableStateFlow(false)
    val isSparkModeActive: StateFlow<Boolean> = _isSparkModeActive.asStateFlow()

    @Volatile
    var onSparkCommandReceived: (suspend (
        commandId: String,
        ownerId: String,
        deviceId: String,
        commandType: com.example.security.CommandType,
        payloadJson: String
    ) -> Pair<CommandLifecycleState, String>)? = null

    init {
        if (autoStartSync) {
            try {
                val listener = FirebaseAuth.AuthStateListener { auth ->
                    if (isStopped) return@AuthStateListener
                    val user = auth.currentUser
                    if (user != null) {
                        if (user.uid != activeSessionUid) {
                            startFirestoreSync()
                        }
                    } else {
                        activeSessionUid = null
                        _sessionClaims.value = VerifiedSessionClaims(uid = "", role = SentinelRole.UNAUTHENTICATED)
                        _isSparkModeActive.value = false
                        clearSnapshotListeners()
                    }
                }
                authStateListener = listener
                FirebaseAuth.getInstance().addAuthStateListener(listener)
            } catch (e: Exception) {
                Log.e(TAG, "Auth state listener setup failed", e)
            }
            startFirestoreSync()
        }
    }

    private fun clearSnapshotListeners() {
        synchronized(snapshotListeners) {
            snapshotListeners.forEach { it.remove() }
            snapshotListeners.clear()
        }
    }

    fun stopFirestoreSync() {
        isStopped = true
        activeSessionUid = null
        clearSnapshotListeners()
        authStateListener?.let { listener ->
            try {
                FirebaseAuth.getInstance().removeAuthStateListener(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Failed removing auth listener", e)
            }
            authStateListener = null
        }
    }

    suspend fun refreshSessionClaims(forceRefresh: Boolean = true): VerifiedSessionClaims {
        val claims = RoleSessionManager.fetchCurrentSessionClaims(forceRefresh = forceRefresh)
        _sessionClaims.value = claims
        _isSparkModeActive.value = com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)
        return claims
    }

    private fun isSparkCmdProcessed(commandId: String): Boolean {
        val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("processed_spark_cmds", "") ?: ""
        return raw.split(',').contains(commandId)
    }

    private fun markSparkCmdProcessed(commandId: String) {
        val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val list = (prefs.getString("processed_spark_cmds", "") ?: "")
            .split(',')
            .filter { it.isNotBlank() }
            .toMutableList()
        if (!list.contains(commandId)) {
            list.add(commandId)
            val trimmed = if (list.size > 120) list.takeLast(120) else list
            prefs.edit().putString("processed_spark_cmds", trimmed.joinToString(",")).apply()
        }
    }

    fun startFirestoreSync() {
        if (isStopped) return
        repoScope.launch {
            try {
                val claims = refreshSessionClaims(forceRefresh = false)
                val sparkActive = com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)
                _isSparkModeActive.value = sparkActive

                if (claims.uid.isBlank() || (claims.role == SentinelRole.UNAUTHENTICATED && !sparkActive)) {
                    clearSnapshotListeners()
                    activeSessionUid = null
                    Log.w(TAG, "User unauthenticated or missing role claim (Spark mode inactive). Skipping Firestore sync listeners.")
                    return@launch
                }

                if (claims.uid == activeSessionUid && synchronized(snapshotListeners) { snapshotListeners.isNotEmpty() }) {
                    return@launch
                }

                clearSnapshotListeners()
                activeSessionUid = claims.uid
                val db = FirebaseFirestore.getInstance()
                val ownerId = claims.ownerId ?: claims.uid
                val localDeviceId = DeviceAgentManager.getLocalDeviceId(context)

                SentinelDiagnosticsLogger.logEnrollmentStep(
                    step = "FIRESTORE_LISTENER_ATTACH",
                    status = "ATTACHING",
                    deviceId = localDeviceId,
                    details = mapOf(
                        "role" to if (sparkActive) "SPARK_OWNER" else claims.role.name,
                        "ownerId" to ownerId.take(8) + "…"
                    ),
                    context = context
                )

                val listenersToAdd = mutableListOf<ListenerRegistration>()

                if (claims.role.isManagedDevice && !claims.deviceId.isNullOrBlank()) {
                    // Managed device (Enterprise custom claim) listens ONLY to its own document.
                    val boundDeviceId = claims.deviceId
                    listenersToAdd += db.collection("users").document(ownerId)
                        .collection("devices").document(boundDeviceId)
                        .addSnapshotListener { doc, e ->
                            if (e != null) {
                                logListenerError(ownerId, e)
                                return@addSnapshotListener
                            }
                            if (doc == null || !doc.exists()) return@addSnapshotListener
                            repoScope.launch {
                                try {
                                    upsertDeviceFromSnapshot(doc, ownerId)
                                } catch (ex: Exception) {
                                    Log.e(TAG, "Error processing device snapshot", ex)
                                }
                            }
                        }
                } else if (claims.role.isAdminConsoleRole || sparkActive) {
                    // Admin console OR Spark free-plan owner listens to its own devices collection.
                    listenersToAdd += db.collection("users").document(ownerId)
                        .collection("devices")
                        .addSnapshotListener { snapshots, e ->
                            if (e != null) {
                                logListenerError(ownerId, e)
                                return@addSnapshotListener
                            }
                            if (snapshots == null) return@addSnapshotListener
                            repoScope.launch {
                                try {
                                    for (dc in snapshots.documentChanges) {
                                        val doc = dc.document
                                        val deviceId = doc.getString("id") ?: doc.id
                                        if (dc.type == DocumentChange.Type.REMOVED) {
                                            dao.deleteDeviceById(deviceId)
                                            continue
                                        }
                                        upsertDeviceFromSnapshot(doc, ownerId)
                                    }
                                } catch (ex: Exception) {
                                    Log.e(TAG, "Error processing devices snapshot", ex)
                                }
                            }
                        }

                    // Spark free mode: also push this device's real record immediately & listen for PENDING commands addressed to THIS phone.
                    if (sparkActive) {
                        repoScope.launch {
                            try {
                                dao.getDeviceById(localDeviceId)?.let { localDev ->
                                    com.example.cloud.SparkDirectFirestoreService.upsertDevice(ownerId, localDev)
                                }
                            } catch (ex: Exception) {
                                Log.w(TAG, "Initial Spark device registration skipped: ${ex.message}")
                            }
                        }

                        listenersToAdd += db.collection("users").document(ownerId)
                            .collection("devices").document(localDeviceId)
                            .collection("commands")
                            .whereEqualTo("status", "PENDING")
                            .addSnapshotListener { snapshots, e ->
                                if (e != null) {
                                    logListenerError(ownerId, e)
                                    return@addSnapshotListener
                                }
                                if (snapshots == null) return@addSnapshotListener
                                repoScope.launch {
                                    for (dc in snapshots.documentChanges) {
                                        if (dc.type != DocumentChange.Type.ADDED && dc.type != DocumentChange.Type.MODIFIED) continue
                                        val doc = dc.document
                                        val cmdId = doc.getString("commandId") ?: doc.id
                                        val docOwnerId = doc.getString("ownerId") ?: ""
                                        val docDeviceId = doc.getString("deviceId") ?: ""
                                        val docStatus = doc.getString("status") ?: ""
                                        val expiresAt = doc.getLong("expiresAt") ?: 0L
                                        val now = System.currentTimeMillis()
                                        val (shouldRun, reason) = com.example.cloud.SparkDirectFirestoreService
                                            .shouldProcessIncomingSparkCommand(
                                                expectedOwnerId = ownerId,
                                                expectedDeviceId = localDeviceId,
                                                docOwnerId = docOwnerId,
                                                docDeviceId = docDeviceId,
                                                docStatus = docStatus,
                                                expiresAt = expiresAt,
                                                nowMs = now,
                                                alreadyProcessed = isSparkCmdProcessed(cmdId)
                                            )
                                        if (!shouldRun) {
                                            if (reason == "Command expired" && !isSparkCmdProcessed(cmdId)) {
                                                markSparkCmdProcessed(cmdId)
                                                com.example.cloud.SparkDirectFirestoreService.acknowledgeDirectCommand(
                                                    ownerId, localDeviceId, cmdId,
                                                    CommandLifecycleState.EXPIRED, "Command TTL expired"
                                                )
                                            }
                                            continue
                                        }

                                        val rawType = doc.getString("commandType") ?: ""
                                        val parsedType = com.example.security.CommandType.fromWireName(rawType)
                                        if (parsedType == null) {
                                            markSparkCmdProcessed(cmdId)
                                            com.example.cloud.SparkDirectFirestoreService.acknowledgeDirectCommand(
                                                ownerId, localDeviceId, cmdId,
                                                CommandLifecycleState.REJECTED, "Unsupported command type: $rawType"
                                            )
                                            continue
                                        }

                                        val payloadJson = doc.getString("payloadJson") ?: "{}"
                                        markSparkCmdProcessed(cmdId)
                                        val handler = onSparkCommandReceived
                                        if (handler != null) {
                                            val (state, detail) = handler(cmdId, ownerId, localDeviceId, parsedType, payloadJson)
                                            com.example.cloud.SparkDirectFirestoreService.acknowledgeDirectCommand(
                                                ownerId, localDeviceId, cmdId, state, detail
                                            )
                                        }
                                    }
                                }
                            }
                    }
                } else {
                    Log.w(TAG, "Role ${claims.role} lacks device sync scope; not attaching listeners.")
                    return@launch
                }

                synchronized(snapshotListeners) {
                    snapshotListeners.addAll(listenersToAdd)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Firestore sync start error: ${e.message}", e)
            }
        }
    }

    private fun logListenerError(ownerId: String, e: Exception) {
        SentinelDiagnosticsLogger.logEnrollmentStep(
            step = "FIRESTORE_LISTENER_ERROR",
            status = "ERROR",
            deviceId = DeviceAgentManager.getLocalDeviceId(context),
            details = mapOf("ownerId" to ownerId.take(8) + "…"),
            error = e,
            context = context
        )
    }

    private suspend fun upsertDeviceFromSnapshot(
        doc: com.google.firebase.firestore.DocumentSnapshot,
        fallbackOwnerId: String
    ) {
        val deviceId = doc.getString("id") ?: doc.id
        val localDeviceId = DeviceAgentManager.getLocalDeviceId(context)
        val cloudLocked = doc.getBoolean("isLocked") ?: false
        val cloudLost = doc.getBoolean("isLostMode") ?: false

        val isLocalLocked = if (deviceId == localDeviceId) {
            PolicyEnforcementManager.isPolicyLocked(context) ||
                com.example.MainActivity.isLockActive
        } else {
            false
        }

        // Prevent stale cloud snapshot from silently overwriting authoritative local unlock on self.
        val finalLocked = if (deviceId == localDeviceId) {
            if (!isLocalLocked && cloudLocked) {
                SentinelDiagnosticsLogger.log(
                    category = DiagnosticCategory.LOCK_STATE,
                    level = DiagnosticLevel.WARN,
                    tag = "STALE_CLOUD_LOCK_PREVENTED",
                    message = "Cloud snapshot has isLocked=true for self, preserving authoritative local unlocked state.",
                    details = mapOf("deviceId" to deviceId),
                    deviceId = deviceId,
                    context = context
                )
                false
            } else {
                isLocalLocked || cloudLocked
            }
        } else {
            cloudLocked
        }

        // Strictly never fabricate telemetry defaults (-1 / -1.0 / -1f / "UNKNOWN" mean unavailable).
        val device = DeviceEntity(
            id = deviceId,
            name = doc.getString("name") ?: "",
            manufacturer = doc.getString("manufacturer") ?: "",
            model = doc.getString("model") ?: "",
            androidVersion = doc.getString("androidVersion") ?: "",
            securityPatch = doc.getString("securityPatch") ?: "",
            batteryPercentage = doc.getLong("batteryPercentage")?.toInt() ?: -1,
            isCharging = doc.getBoolean("isCharging") ?: false,
            networkStatus = doc.getString("networkStatus") ?: "UNKNOWN",
            storageTotalGb = doc.getDouble("storageTotalGb") ?: -1.0,
            storageUsedGb = doc.getDouble("storageUsedGb") ?: -1.0,
            ramTotalGb = doc.getDouble("ramTotalGb") ?: -1.0,
            ramUsedGb = doc.getDouble("ramUsedGb") ?: -1.0,
            isOnline = doc.getBoolean("isOnline") ?: false,
            lastActiveTime = doc.getLong("lastActiveTime") ?: 0L,
            healthScore = doc.getLong("healthScore")?.toInt() ?: -1,
            latitude = doc.getDouble("latitude"),
            longitude = doc.getDouble("longitude"),
            locationAccuracyMeters = doc.getDouble("locationAccuracyMeters")?.toFloat() ?: -1f,
            isLostMode = cloudLost,
            customLostMessage = doc.getString("customLostMessage") ?: "",
            customLostContact = doc.getString("customLostContact") ?: "",
            isLocked = finalLocked,
            isAlarmActive = doc.getBoolean("isAlarmActive") ?: false,
            ownerId = doc.getString("ownerId") ?: fallbackOwnerId,
            enrollmentState = doc.getString("enrollmentState") ?: "ENROLLED",
            provisioningLevel = doc.getString("provisioningLevel") ?: "NOT PROVISIONED",
            telemetryTimestamp = doc.getLong("telemetryTimestamp") ?: 0L
        )
        dao.insertDevice(device)
    }

    val allDevices: Flow<List<DeviceEntity>> = dao.getAllDevicesFlow()
    val allAuditLogs: Flow<List<AuditLogEntity>> = dao.getAllAuditLogsFlow()
    val allCommands: Flow<List<CommandEntity>> = dao.getAllCommandsFlow()

    suspend fun getDeviceById(id: String) = dao.getDeviceById(id)

    suspend fun insertDevice(device: DeviceEntity, syncToCloud: Boolean = true) {
        dao.insertDevice(device)
        if (syncToCloud) {
            syncDeviceMetadataToFirestore(device)
        }
    }

    suspend fun updateDevice(device: DeviceEntity, syncToCloud: Boolean = true) {
        dao.updateDevice(device)
        if (syncToCloud) {
            syncDeviceMetadataToFirestore(device)
        }
    }

    suspend fun updateDeviceStatsAndLocation(
        id: String,
        lat: Double?,
        lng: Double?,
        battery: Int,
        isCharging: Boolean,
        network: String,
        storageTotal: Double,
        storageUsed: Double,
        ramTotal: Double,
        ramUsed: Double,
        healthScore: Int,
        lastActiveTime: Long,
        syncToCloud: Boolean = true,
        accuracyMeters: Float = -1f,
        telemetryTimestamp: Long = lastActiveTime,
        provisioningLevel: String = "NOT PROVISIONED"
    ) {
        dao.updateDeviceStatsAndLocation(
            id = id,
            lat = lat,
            lng = lng,
            accuracyMeters = accuracyMeters,
            battery = battery,
            isCharging = isCharging,
            network = network,
            storageTotal = storageTotal,
            storageUsed = storageUsed,
            ramTotal = ramTotal,
            ramUsed = ramUsed,
            healthScore = healthScore,
            lastActiveTime = lastActiveTime,
            telemetryTimestamp = telemetryTimestamp,
            provisioningLevel = provisioningLevel
        )
        if (syncToCloud) {
            dao.getDeviceById(id)?.let { updated ->
                syncTelemetryToFirestore(updated)
            }
        }
    }

    suspend fun deleteDeviceById(id: String) {
        dao.deleteDeviceById(id)
        // NOTE: Cloud device deletion/revocation is performed exclusively by backend Cloud Function `revokeDevice`.
    }

    suspend fun insertAuditLog(log: AuditLogEntity) {
        // Cloud audit logs are server-written and immutable per firestore.rules; persist local audit trail in Room.
        dao.insertAuditLog(log)
    }

    suspend fun clearAllAuditLogs() = dao.clearAllAuditLogs()

    /**
     * Records a command locally in Room.
     *
     * Under SentinelX v2 zero-trust rules, clients CANNOT directly create or sign commands
     * in Firestore; cloud dispatch MUST go through the `issueCommand` Cloud Function which
     * authorizes the caller's role and attaches an ECDSA P-256 signature.
     */
    suspend fun insertCommand(command: CommandEntity, syncToCloud: Boolean = false) {
        val normalized = if (command.status.isBlank() || command.status == "Pending" || command.status == "Pending sync") {
            command.copy(status = CommandLifecycleState.CREATED.name)
        } else {
            command
        }
        dao.insertCommand(normalized)
        if (syncToCloud) {
            Log.i(
                TAG,
                "Command ${normalized.commandId} stored locally as ${normalized.status}. " +
                    "Direct client Firestore command creation is disabled; use backend issueCommand Cloud Function."
            )
        }
    }

    suspend fun updateCommand(command: CommandEntity) = dao.updateCommand(command)
    suspend fun updateCommandStatus(commandId: String, status: String) = dao.updateCommandStatus(commandId, status)

    suspend fun updateCommandLifecycle(
        commandId: String,
        status: CommandLifecycleState,
        executedAt: Long = System.currentTimeMillis(),
        errorMessage: String = ""
    ) {
        dao.updateCommandLifecycle(
            commandId = commandId,
            status = status.name,
            executedAt = executedAt,
            errorMessage = errorMessage
        )
    }

    suspend fun getPendingCommands(): List<CommandEntity> = dao.getPendingCommands()
    suspend fun getPendingCommandsForDevice(deviceId: String): List<CommandEntity> =
        dao.getPendingCommandsForDevice(deviceId)

    /**
     * Syncs only bounded non-secret telemetry fields permitted by `firestore.rules` for a DEVICE role.
     */
    fun syncTelemetryToFirestore(device: DeviceEntity) {
        try {
            val claims = _sessionClaims.value
            val ownerId = claims.ownerId ?: claims.uid
            val sparkActive = com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)
            if (sparkActive && ownerId.isNotBlank() && device.id == DeviceAgentManager.getLocalDeviceId(context)) {
                val safeMap = com.example.cloud.SparkDirectFirestoreService.buildSafeDeviceMap(ownerId, device)
                FirebaseFirestore.getInstance()
                    .collection("users").document(ownerId)
                    .collection("devices").document(device.id)
                    .set(safeMap, SetOptions.merge())
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Spark telemetry update failed for ${device.id}: ${e.message}")
                    }
                return
            }
            if (claims.ownerId == null || !claims.role.isManagedDevice || claims.deviceId != device.id) {
                Log.d(TAG, "Skipping device telemetry Firestore update (role=${claims.role}, bound=${claims.deviceId}).")
                return
            }

            val telemetryMap = hashMapOf<String, Any?>(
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
                "latitude" to device.latitude,
                "longitude" to device.longitude,
                "locationAccuracyMeters" to device.locationAccuracyMeters,
                "androidVersion" to device.androidVersion,
                "securityPatch" to device.securityPatch,
                "provisioningLevel" to device.provisioningLevel
            )

            FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("devices").document(device.id)
                .set(telemetryMap, SetOptions.merge())
                .addOnFailureListener { e ->
                    Log.w(TAG, "Device telemetry update failed for ${device.id}: ${e.message}")
                }
        } catch (e: Exception) {
            Log.w(TAG, "Telemetry sync exception: ${e.message}")
        }
    }

    /**
     * Syncs ONLY rule-permitted fields depending on verified session role:
     * - Admin writer (`SUPER_ADMIN`/`ADMIN`): `name`, `customLostMessage`, `customLostContact`
     * - Managed device (`DEVICE` for itself): bounded telemetry fields
     * Strictly never includes forbidden secret fields (`smsSecret`, `pin`, `password`, etc.).
     */
    private fun syncDeviceMetadataToFirestore(device: DeviceEntity) {
        try {
            val claims = _sessionClaims.value
            val ownerId = claims.ownerId ?: claims.uid
            if (ownerId.isBlank()) return
            val db = FirebaseFirestore.getInstance()

            if (com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, claims)) {
                val safeMap = com.example.cloud.SparkDirectFirestoreService.buildSafeDeviceMap(ownerId, device)
                db.collection("users").document(ownerId)
                    .collection("devices").document(device.id)
                    .set(safeMap, SetOptions.merge())
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Spark device metadata update failed for ${device.id}: ${e.message}")
                    }
                return
            }

            if (claims.ownerId == null) return
            if (claims.role.isManagedDevice && claims.deviceId == device.id) {
                syncTelemetryToFirestore(device)
                return
            }

            if (claims.role.canIssueCommands && ownerId == claims.uid) {
                val allowedAdminFields = hashMapOf<String, Any>(
                    "name" to device.name,
                    "customLostMessage" to device.customLostMessage,
                    "customLostContact" to device.customLostContact
                )
                db.collection("users").document(ownerId)
                    .collection("devices").document(device.id)
                    .update(allowedAdminFields)
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Admin metadata update failed for ${device.id}: ${e.message}")
                    }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Firestore metadata sync exception: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SentinelRepository"
    }
}
