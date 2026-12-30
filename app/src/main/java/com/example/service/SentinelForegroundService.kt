package com.example.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.data.AuditLogEntity
import com.example.data.CommandEntity
import com.example.data.SentinelDatabase
import com.example.data.SentinelRepository
import com.example.security.CommandLifecycleState
import com.example.security.RoleSessionManager
import com.example.security.SecureCredentialStore
import com.example.security.SecureStorageUnavailableException
import com.example.security.SentinelRole
import com.example.security.SignedCommandEnvelope
import com.example.util.DeviceAdminHelper
import com.example.util.PolicyEnforcementManager
import com.example.util.SecurityPolicyState
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Persistent foreground security daemon for a managed device.
 *
 * Security invariants:
 * - Single command listener ONLY (no duplicate `devices` listener — `SentinelRepository` owns device inventory sync).
 * - Executes Firestore commands EXCLUSIVELY through ECDSA P-256 verification via
 *   [PolicyEnforcementManager.executeVerifiedSignedCommand]. Unsigned or malformed commands are rejected.
 * - Rejects unknown/unsupported commands truthfully (never returns fake success).
 * - Provides real acoustic siren playback via [startAlarmSiren] / [stopAlarmSiren].
 * - Hides the "Pause Monitor" notification action while locked or operating as Device Owner.
 */
class SentinelForegroundService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var repository: SentinelRepository

    private var securityReceiver: BroadcastReceiver? = null
    private var toneGenerator: ToneGenerator? = null
    private var serviceAlarmJob: Job? = null
    private var monitoringJob: Job? = null

    private var authStateListener: FirebaseAuth.AuthStateListener? = null
    private var commandListenerReg: ListenerRegistration? = null
    private var currentListeningUid: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isServiceRunning.value = true
        PolicyEnforcementManager.reconcilePolicyOnBoot(applicationContext)
        val dao = SentinelDatabase.getDatabase(applicationContext).sentinelDao()
        repository = SentinelRepository(dao, autoStartSync = false)
        createNotificationChannel()
        startCommandListener()
        registerSecurityReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_SERVICE

        when (action) {
            ACTION_STOP_SERVICE -> {
                if (PolicyEnforcementManager.isPolicyLocked(applicationContext) ||
                    PolicyEnforcementManager.isDeviceOwner(applicationContext)
                ) {
                    Log.w(TAG, "Ignoring stop request while device is locked or managed by Device Owner.")
                    return START_STICKY
                }
                Log.i(TAG, "Stopping SentinelForegroundService upon user request.")
                _isServiceRunning.value = false
                cancelSelfHealingAlarm()
                stopLocalAlarmTone()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_SIREN -> {
                val started = startForegroundSafely(
                    buildNotification(
                        title = "SentinelX Lost Mode Alarm Active",
                        contentText = "Emergency deterrent siren active",
                        isHighPriority = true
                    )
                )
                if (started) {
                    playServiceEmergencySiren()
                }
            }
            ACTION_STOP_SIREN -> {
                stopLocalAlarmTone()
                val notifMgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                notifMgr?.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = "SentinelX Security Active",
                        contentText = "Monitoring device security state"
                    )
                )
            }
            ACTION_LOCK_COMMAND -> {
                Log.w(TAG, "Local ACTION_LOCK_COMMAND intent received in Foreground Service.")
                serviceScope.launch {
                    processLockPayload(
                        payloadMessage = intent?.getStringExtra(EXTRA_LOCK_MESSAGE)
                            ?: "Device locked by SentinelX policy",
                        payloadContact = intent?.getStringExtra(EXTRA_LOCK_CONTACT) ?: ""
                    )
                }
            }
            ACTION_START_SERVICE -> {
                val notification = buildNotification(
                    title = "SentinelX Security Active",
                    contentText = "Provisioning: ${PolicyEnforcementManager.getProvisioningLevelLabel(applicationContext)}"
                )

                val started = startForegroundSafely(notification)
                if (!started) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startCommandListener()
                startMonitoringLoop()
                scheduleSelfHealingAlarm()
            }
        }
        return START_STICKY
    }

    private fun startForegroundSafely(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val locationGranted =
                checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED

            var foregroundServiceType = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                foregroundServiceType = foregroundServiceType or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            if (locationGranted && MainActivity.isMainActivityInForeground) {
                foregroundServiceType = foregroundServiceType or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }

            return try {
                if (foregroundServiceType != 0) {
                    startForeground(NOTIFICATION_ID, notification, foregroundServiceType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "FGS start failed: ${e.message}. Retrying with minimal type.")
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                    true
                } catch (e2: Exception) {
                    Log.e(TAG, "Fallback FGS start failed: ${e2.message}")
                    false
                }
            }
        }
        return try {
            startForeground(NOTIFICATION_ID, notification)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Legacy startForeground failed: ${e.message}")
            false
        }
    }

    private fun scheduleSelfHealingAlarm() {
        try {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val alarmIntent = Intent(applicationContext, com.example.receiver.BootReceiver::class.java).apply {
                action = "com.example.ACTION_PING_SERVICE"
            }
            val pendingAlarm = PendingIntent.getBroadcast(
                applicationContext,
                3003,
                alarmIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                pendingAlarm
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule self-healing alarm", e)
        }
    }

    private fun cancelSelfHealingAlarm() {
        try {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val alarmIntent = Intent(applicationContext, com.example.receiver.BootReceiver::class.java).apply {
                action = "com.example.ACTION_PING_SERVICE"
            }
            val pendingAlarm = PendingIntent.getBroadcast(
                applicationContext,
                3003,
                alarmIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pendingAlarm != null) {
                alarmManager.cancel(pendingAlarm)
                pendingAlarm.cancel()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel self-healing alarm: ${e.message}")
        }
    }

    private fun startCommandListener() {
        try {
            val auth = FirebaseAuth.getInstance()
            if (authStateListener == null) {
                val listener = FirebaseAuth.AuthStateListener { fbAuth ->
                    val uid = fbAuth.currentUser?.uid
                    if (uid != null && uid != currentListeningUid) {
                        serviceScope.launch { attachCommandListenerIfDevice(uid) }
                    } else if (uid == null) {
                        detachFirestoreListeners()
                    }
                }
                authStateListener = listener
                auth.addAuthStateListener(listener)
            }

            val uid = auth.currentUser?.uid
            if (uid != null && uid != currentListeningUid) {
                serviceScope.launch { attachCommandListenerIfDevice(uid) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Command listener startup failed: ${e.message}")
        }
    }

    private fun detachFirestoreListeners() {
        commandListenerReg?.remove()
        commandListenerReg = null
        currentListeningUid = null
    }

    private suspend fun attachCommandListenerIfDevice(expectedUid: String) {
        try {
            val claims = RoleSessionManager.fetchCurrentSessionClaims(forceRefresh = false)
            if (claims.uid != expectedUid || claims.role != SentinelRole.DEVICE) {
                detachFirestoreListeners()
                Log.i(TAG, "Command listener skipped (role=${claims.role}; requires bound DEVICE role).")
                return
            }
            val ownerId = claims.ownerId ?: return
            val boundDeviceId = claims.deviceId ?: return

            detachFirestoreListeners()
            currentListeningUid = expectedUid

            reconcilePendingCloudCommands(boundDeviceId, ownerId)

            val firestore = FirebaseFirestore.getInstance()
            commandListenerReg = firestore.collection("users").document(ownerId)
                .collection("devices").document(boundDeviceId)
                .collection("commands")
                .addSnapshotListener { snapshots, e ->
                    if (e != null) {
                        Log.w(TAG, "Command snapshot listener error: ${e.message}")
                        return@addSnapshotListener
                    }
                    if (snapshots == null) return@addSnapshotListener

                    for (dc in snapshots.documentChanges) {
                        if (dc.type != DocumentChange.Type.ADDED && dc.type != DocumentChange.Type.MODIFIED) continue
                        val doc = dc.document
                        val status = CommandLifecycleState.fromWireName(doc.getString("status"))
                        if (status != CommandLifecycleState.AUTHORIZED && status != CommandLifecycleState.DELIVERED) {
                            continue
                        }

                        val commandId = doc.getString("commandId") ?: doc.id
                        if (PolicyEnforcementManager.isCommandProcessed(applicationContext, commandId)) {
                            continue
                        }

                        val envelope = envelopeFromDoc(doc, status.name)
                        val senderId = doc.getString("senderId") ?: ""

                        serviceScope.launch {
                            handleSignedCommand(doc.reference, envelope, senderId, boundDeviceId, ownerId)
                        }
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "Command listener initialization failed: ${e.message}")
        }
    }

    private suspend fun reconcilePendingCloudCommands(boundDeviceId: String, ownerId: String) {
        try {
            val snap = FirebaseFirestore.getInstance()
                .collection("users").document(ownerId)
                .collection("devices").document(boundDeviceId)
                .collection("commands")
                .whereIn("status", listOf(CommandLifecycleState.AUTHORIZED.name, CommandLifecycleState.DELIVERED.name))
                .get()
                .await()
            for (doc in snap.documents) {
                val status = CommandLifecycleState.fromWireName(doc.getString("status")) ?: continue
                val commandId = doc.getString("commandId") ?: doc.id
                if (PolicyEnforcementManager.isCommandProcessed(applicationContext, commandId)) continue
                val envelope = envelopeFromDoc(doc, status.name)
                val senderId = doc.getString("senderId") ?: ""
                handleSignedCommand(doc.reference, envelope, senderId, boundDeviceId, ownerId)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Pending command reconciliation skipped: ${e.message}")
        }
    }

    private fun envelopeFromDoc(
        doc: com.google.firebase.firestore.DocumentSnapshot,
        statusName: String
    ): SignedCommandEnvelope {
        val commandId = doc.getString("commandId") ?: doc.id
        return SignedCommandEnvelope(
            commandId = commandId,
            ownerId = doc.getString("ownerId") ?: "",
            deviceId = doc.getString("deviceId") ?: "",
            commandType = doc.getString("commandType") ?: "",
            payloadJson = doc.getString("payloadJson") ?: "{}",
            issuedAt = doc.getLong("issuedAt") ?: 0L,
            expiresAt = doc.getLong("expiresAt") ?: 0L,
            nonce = doc.getString("nonce") ?: "",
            protocolVersion = doc.getLong("protocolVersion")?.toInt() ?: 0,
            signature = doc.getString("signature") ?: "",
            status = statusName
        )
    }

    private suspend fun handleSignedCommand(
        docRef: com.google.firebase.firestore.DocumentReference,
        envelope: SignedCommandEnvelope,
        senderId: String,
        expectedDeviceId: String,
        expectedOwnerId: String
    ) {
        val dao = SentinelDatabase.getDatabase(applicationContext).sentinelDao()
        val verifyPublicKey = try {
            SecureCredentialStore.getCommandVerifyPublicKey(applicationContext)
        } catch (e: SecureStorageUnavailableException) {
            Log.e(TAG, "Encrypted vault unavailable; failing closed for command ${envelope.commandId}", e)
            null
        }

        if (verifyPublicKey.isNullOrBlank()) {
            val msg = "Trusted verification public key unavailable"
            docRef.update(
                mapOf(
                    "status" to CommandLifecycleState.REJECTED.name,
                    "executedAt" to System.currentTimeMillis(),
                    "errorMessage" to msg
                )
            )
            dao.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "Rejected command ${envelope.commandId}: $msg",
                    level = "WARNING",
                    deviceId = expectedDeviceId
                )
            )
            return
        }

        dao.insertCommand(
            CommandEntity(
                commandId = envelope.commandId,
                type = envelope.commandType,
                targetDeviceId = envelope.deviceId,
                senderId = senderId,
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

        val (terminalState, detail) = PolicyEnforcementManager.executeVerifiedSignedCommand(
            context = applicationContext,
            envelope = envelope,
            expectedDeviceId = expectedDeviceId,
            expectedOwnerId = expectedOwnerId,
            trustedPublicKeySpki = verifyPublicKey
        )

        val now = System.currentTimeMillis()
        val detailMessage = if (terminalState == CommandLifecycleState.SUCCEEDED) "" else detail.take(256)
        dao.updateCommandLifecycle(
            commandId = envelope.commandId,
            status = terminalState.name,
            executedAt = now,
            errorMessage = detailMessage
        )
        val ackResult = com.example.cloud.SentinelCloudFunctionsService.acknowledgeCommand(
            ownerId = expectedOwnerId,
            deviceId = expectedDeviceId,
            commandId = envelope.commandId,
            status = terminalState,
            errorMessage = detailMessage
        )
        if (ackResult is com.example.cloud.CloudCallResult.Failure) {
            try {
                docRef.update(
                    mapOf(
                        "status" to terminalState.name,
                        "executedAt" to now,
                        "errorMessage" to detailMessage
                    )
                ).await()
            } catch (e: Exception) {
                Log.w(TAG, "Fallback command ack failed for ${envelope.commandId}: ${e.message}")
            }
        }
    }

    private fun stopLocalAlarmTone() {
        serviceAlarmJob?.cancel()
        serviceAlarmJob = null
        try {
            toneGenerator?.stopTone()
            toneGenerator?.release()
            toneGenerator = null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop alarm tone", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SentinelX Security Channel",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Maintains security policy enforcement and verified command monitoring"
            }
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, contentText: String, isHighPriority: Boolean = false): Notification {
        val pendingIntent: PendingIntent = Intent(this, MainActivity::class.java).let { notificationIntent ->
            notificationIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            PendingIntent.getActivity(
                this,
                0,
                notificationIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(if (isHighPriority) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(if (isHighPriority) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_SERVICE)

        if (isHighPriority) {
            builder.setFullScreenIntent(pendingIntent, true)
        }

        // Hide Pause Monitor button while locked or when operating as Device Owner.
        val isRestricted = PolicyEnforcementManager.isPolicyLocked(applicationContext) ||
            PolicyEnforcementManager.isDeviceOwner(applicationContext)
        if (!isRestricted) {
            val stopIntent = Intent(this, SentinelForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            val stopPendingIntent = PendingIntent.getService(
                this,
                1,
                stopIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Pause Monitor",
                stopPendingIntent
            )
        }

        return builder.build()
    }

    private fun registerSecurityReceiver() {
        if (securityReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                val action = intent?.action ?: return
                serviceScope.launch {
                    try {
                        val localId = DeviceAgentManager.getLocalDeviceId(applicationContext)
                        val localDevice = repository.getDeviceById(localId) ?: return@launch
                        val isLocked = localDevice.isLocked || localDevice.isLostMode ||
                            PolicyEnforcementManager.isPolicyLocked(applicationContext)

                        when (action) {
                            Intent.ACTION_POWER_DISCONNECTED -> {
                                repository.insertAuditLog(
                                    AuditLogEntity(
                                        timestamp = System.currentTimeMillis(),
                                        message = "External power supply disconnected.",
                                        level = if (isLocked) "CRITICAL" else "INFO",
                                        deviceId = localId
                                    )
                                )
                                if (isLocked) {
                                    repository.updateDevice(localDevice.copy(isAlarmActive = true), syncToCloud = false)
                                    playServiceEmergencySiren()
                                }
                            }
                            Intent.ACTION_POWER_CONNECTED -> {
                                repository.insertAuditLog(
                                    AuditLogEntity(
                                        timestamp = System.currentTimeMillis(),
                                        message = "External power supply connected.",
                                        level = "INFO",
                                        deviceId = localId
                                    )
                                )
                            }
                            Intent.ACTION_AIRPLANE_MODE_CHANGED -> {
                                val isAirplaneModeOn = Settings.Global.getInt(
                                    context.contentResolver,
                                    Settings.Global.AIRPLANE_MODE_ON, 0
                                ) != 0

                                repository.insertAuditLog(
                                    AuditLogEntity(
                                        timestamp = System.currentTimeMillis(),
                                        message = "Airplane mode changed. Enabled = $isAirplaneModeOn",
                                        level = if (isAirplaneModeOn && isLocked) "CRITICAL" else "INFO",
                                        deviceId = localId
                                    )
                                )

                                if (isAirplaneModeOn && isLocked) {
                                    repository.updateDevice(localDevice.copy(isAlarmActive = true), syncToCloud = false)
                                    playServiceEmergencySiren()
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in securityReceiver", e)
                    }
                }
            }
        }
        securityReceiver = receiver
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun unregisterSecurityReceiver() {
        securityReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering securityReceiver: ${e.message}")
            }
        }
        securityReceiver = null
        stopLocalAlarmTone()
    }

    private fun playServiceEmergencySiren() {
        serviceAlarmJob?.cancel()
        serviceAlarmJob = serviceScope.launch {
            var localToneGen: ToneGenerator? = null
            try {
                localToneGen = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                toneGenerator = localToneGen
                var count = 0
                while (isActive && count < 30) {
                    localToneGen.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 1500)
                    delay(2000)
                    count++
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error playing service siren", e)
            } finally {
                try {
                    localToneGen?.stopTone()
                    localToneGen?.release()
                } catch (_: Exception) {
                }
                if (toneGenerator === localToneGen) {
                    toneGenerator = null
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.w(TAG, "Application task removed; restarting SentinelForegroundService.")
        startService(applicationContext)
    }

    private suspend fun processLockPayload(payloadMessage: String, payloadContact: String) {
        val prefs = applicationContext.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("central_lock_enforced", true)
            .putString("lost_mode_message", payloadMessage)
            .putString("lost_mode_contact", payloadContact)
            .apply()
        PolicyEnforcementManager.setPolicyState(applicationContext, SecurityPolicyState.LOCKED, "Local lock intent")
        PolicyEnforcementManager.enforceCurrentPolicy(applicationContext, "Local lock intent")
        DeviceAdminHelper.lockDeviceScreenNow(applicationContext)
    }

    private fun startMonitoringLoop() {
        if (monitoringJob?.isActive == true) return
        monitoringJob = serviceScope.launch {
            val agentManager = DeviceAgentManager(applicationContext, repository)
            while (isActive) {
                var isLockedOrPending = false
                try {
                    val updatedDevice = agentManager.enrollOrUpdateLocalDeviceAgent()
                    val prefs = applicationContext.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                    val localDeviceId = DeviceAgentManager.getLocalDeviceId(applicationContext)
                    val expireTime = prefs.getLong("timed_lock_expire_$localDeviceId", 0L)

                    isLockedOrPending = updatedDevice.isLocked || updatedDevice.isLostMode || expireTime > 0L

                    if (expireTime > 0L && System.currentTimeMillis() >= expireTime) {
                        prefs.edit()
                            .remove("timed_lock_expire_$localDeviceId")
                            .putBoolean("central_lock_enforced", true)
                            .apply()

                        PolicyEnforcementManager.setPolicyState(
                            applicationContext,
                            SecurityPolicyState.LOCKED,
                            "Timed Auto-Lock Expired"
                        )
                        PolicyEnforcementManager.enforceCurrentPolicy(applicationContext, "Timed Auto-Lock Expired")
                        DeviceAdminHelper.lockDeviceScreenNow(applicationContext)
                        MainActivity.relaunchFromApplication(applicationContext)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in telemetry monitoring loop: ${e.message}")
                }
                delay(if (isLockedOrPending) 15_000L else 60_000L)
            }
        }
    }

    override fun onDestroy() {
        _isServiceRunning.value = false
        super.onDestroy()
        authStateListener?.let { listener ->
            try {
                FirebaseAuth.getInstance().removeAuthStateListener(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Error removing AuthStateListener: ${e.message}")
            }
        }
        authStateListener = null
        detachFirestoreListeners()
        monitoringJob?.cancel()
        unregisterSecurityReceiver()
        repository.stopFirestoreSync()
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "SentinelFGService"
        const val CHANNEL_ID = "sentinel_security_service_channel"
        const val NOTIFICATION_ID = 8801

        private val _isServiceRunning = MutableStateFlow(false)
        val isServiceRunningFlow: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

        const val ACTION_START_SERVICE = "com.example.service.ACTION_START_SERVICE"
        const val ACTION_STOP_SERVICE = "com.example.service.ACTION_STOP_SERVICE"
        const val ACTION_LOCK_COMMAND = "com.example.service.ACTION_LOCK_COMMAND"
        const val ACTION_START_SIREN = "com.example.service.ACTION_START_SIREN"
        const val ACTION_STOP_SIREN = "com.example.service.ACTION_STOP_SIREN"

        const val EXTRA_LOCK_MESSAGE = "extra_lock_message"
        const val EXTRA_LOCK_CONTACT = "extra_lock_contact"

        fun startService(context: Context) {
            try {
                val intent = Intent(context, SentinelForegroundService::class.java).apply {
                    action = ACTION_START_SERVICE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start service: ${e.message}")
            }
        }

        fun startAlarmSiren(context: Context) {
            try {
                val intent = Intent(context, SentinelForegroundService::class.java).apply {
                    action = ACTION_START_SIREN
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start alarm siren: ${e.message}")
            }
        }

        fun stopAlarmSiren(context: Context) {
            try {
                val intent = Intent(context, SentinelForegroundService::class.java).apply {
                    action = ACTION_STOP_SIREN
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stop alarm siren: ${e.message}")
            }
        }

        fun sendLockCommand(context: Context, message: String = "", contact: String = "") {
            try {
                val intent = Intent(context, SentinelForegroundService::class.java).apply {
                    action = ACTION_LOCK_COMMAND
                    putExtra(EXTRA_LOCK_MESSAGE, message)
                    putExtra(EXTRA_LOCK_CONTACT, contact)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send lock command: ${e.message}")
            }
        }

        fun stopService(context: Context) {
            try {
                val intent = Intent(context, SentinelForegroundService::class.java).apply {
                    action = ACTION_STOP_SERVICE
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stop service: ${e.message}")
            }
        }
    }
}
