package com.example.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.example.data.AuditLogEntity
import com.example.data.SentinelDatabase
import com.example.data.SentinelRepository
import com.example.service.DeviceAgentManager
import com.example.service.HeartbeatWorker
import com.example.service.SentinelForegroundService
import com.example.util.DeviceAdminHelper
import com.example.util.PolicyEnforcementManager
import com.example.util.SecurityPolicyState
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.UUID

class BootReceiver : BroadcastReceiver() {

    private fun runAsyncWithResult(block: suspend () -> Unit) {
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.e(TAG, "Async receiver task failed", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        Log.i(TAG, "[BOOT] BootReceiver triggered with action: $action")

        if (action == "com.example.ACTION_TIMED_AUTO_LOCK") {
            val localDeviceId = DeviceAgentManager.getLocalDeviceId(appContext)
            val targetDeviceId = intent.getStringExtra("target_device_id") ?: localDeviceId
            val isTargetingLocalDevice = (targetDeviceId == localDeviceId)

            Log.w(TAG, "TIMED AUTO-LOCK ALARM EXPIRED for target '$targetDeviceId' (isLocal=$isTargetingLocalDevice)")

            if (!isTargetingLocalDevice) {
                runAsyncWithResult {
                    val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
                    val repo = SentinelRepository(dao, autoStartSync = false)
                    try {
                        repo.insertAuditLog(
                            AuditLogEntity(
                                timestamp = System.currentTimeMillis(),
                                message = "REMOTE TIMED AUTO-LOCK EXPIRED: Target '$targetDeviceId' reached scheduled timer limit. " +
                                    "Unsigned direct Firestore writes are disabled in SentinelX v2; issue LOCK_DEVICE via backend issueCommand.",
                                level = "WARNING",
                                deviceId = targetDeviceId
                            )
                        )
                    } finally {
                        repo.stopFirestoreSync()
                    }
                }
                return
            }

            // Target IS THIS LOCAL DEVICE -> Enforce local screen lock
            val prefs = appContext.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            prefs.edit().putBoolean("central_lock_enforced", true).apply()

            try {
                PolicyEnforcementManager.setPolicyState(
                    appContext,
                    SecurityPolicyState.LOCKED,
                    "Timed Auto-Lock Expired"
                )
                PolicyEnforcementManager.enforceCurrentPolicy(appContext, "Timed Auto-Lock Expired")
                DeviceAdminHelper.lockDeviceScreenNow(appContext)
                com.example.MainActivity.relaunchFromApplication(appContext)
            } catch (e: Exception) {
                Log.e(TAG, "Error enforcing policy on timed auto lock", e)
            }

            runAsyncWithResult {
                val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
                val repo = SentinelRepository(dao, autoStartSync = false)
                try {
                    val dev = repo.getDeviceById(localDeviceId)
                    if (dev != null) {
                        repo.updateDevice(
                            dev.copy(
                                isLocked = true,
                                customLostMessage = "TIMED AUTO-LOCK EXPIRED • DEVICE LOCKED BY OWNER POLICY"
                            )
                        )
                    }
                    repo.insertAuditLog(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            message = "BACKGROUND TIMED AUTO-LOCK EXPIRED: Local device auto-locked after scheduled timer limit!",
                            level = "WARNING",
                            deviceId = localDeviceId
                        )
                    )
                } finally {
                    repo.stopFirestoreSync()
                }
            }
            return
        }

        // SIM card tamper / change anti-theft trigger (ignore transient NOT_READY during normal boot)
        if (action == "android.intent.action.SIM_STATE_CHANGED") {
            val simExtra = intent.getStringExtra("ss") ?: return
            Log.i(TAG, "SIM STATE CHANGED DETECTED: ss=$simExtra")
            if (simExtra == "ABSENT" || simExtra == "LOCKED") {
                val prefs = appContext.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                val simLockdownEnabled = prefs.getBoolean("sim_tamper_lockdown_enabled", false)
                if (simLockdownEnabled) {
                    Log.w(TAG, "SIM TAMPER DETECTED ($simExtra): Enforcing lockdown!")
                    prefs.edit().putBoolean("central_lock_enforced", true).apply()

                    try {
                        PolicyEnforcementManager.setPolicyState(
                            appContext,
                            SecurityPolicyState.LOCKED,
                            "SIM Tamper Detected ($simExtra)"
                        )
                        PolicyEnforcementManager.enforceCurrentPolicy(appContext, "SIM Tamper")
                        DeviceAdminHelper.lockDeviceScreenNow(appContext)
                        com.example.MainActivity.relaunchFromApplication(appContext)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error enforcing SIM tamper policy", e)
                    }

                    runAsyncWithResult {
                        val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
                        val repo = SentinelRepository(dao, autoStartSync = false)
                        try {
                            val localId = DeviceAgentManager.getLocalDeviceId(appContext)
                            val dev = repo.getDeviceById(localId)
                            if (dev != null) {
                                repo.updateDevice(
                                    dev.copy(
                                        isLocked = true,
                                        isLostMode = true,
                                        customLostMessage = "SIM TAMPER DETECTED • DEVICE LOCKED"
                                    )
                                )
                            }
                            repo.insertAuditLog(
                                AuditLogEntity(
                                    timestamp = System.currentTimeMillis(),
                                    message = "SIM CARD TAMPER ALERT: SIM card was removed or locked ($simExtra). Emergency lockdown enforced.",
                                    level = "CRITICAL",
                                    deviceId = localId
                                )
                            )
                        } finally {
                            repo.stopFirestoreSync()
                        }
                    }
                }
            }
            return
        }

        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_USER_PRESENT ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.example.ACTION_PING_SERVICE" ||
            action == "android.net.conn.CONNECTIVITY_CHANGE"
        ) {
            Log.i(TAG, "[BOOT/CONNECTIVITY] Reconciling DPC security policy on action: $action")
            try {
                PolicyEnforcementManager.reconcilePolicyOnBoot(appContext)
            } catch (e: Exception) {
                Log.e(TAG, "[BOOT] Error reconciling policy", e)
            }

            if (action == "android.net.conn.CONNECTIVITY_CHANGE") {
                try {
                    val isConnected = isNetworkConnected(appContext)
                    if (isConnected) {
                        val state = PolicyEnforcementManager.getCurrentPolicyState(appContext)
                        val isLocked = PolicyEnforcementManager.isPolicyLocked(appContext)
                        val notificationManager =
                            appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        if (notificationManager != null) {
                            val channelId = "sentinel_channel_main"
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                val existing = notificationManager.getNotificationChannel(channelId)
                                if (existing == null) {
                                    notificationManager.createNotificationChannel(
                                        NotificationChannel(
                                            channelId,
                                            "SentinelX Status Alerts",
                                            NotificationManager.IMPORTANCE_DEFAULT
                                        )
                                    )
                                }
                            }
                            val notif = NotificationCompat.Builder(appContext, channelId)
                                .setContentTitle("SentinelX Network Connected")
                                .setContentText("Status: ${if (isLocked) "LOCKED ($state)" else "ACTIVE ($state)"} • Ready for commands")
                                .setSmallIcon(android.R.drawable.ic_dialog_info)
                                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                                .setAutoCancel(true)
                                .build()
                            notificationManager.notify(7788, notif)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error posting network status notification", e)
                }
            }

            try {
                val workRequest = OneTimeWorkRequestBuilder<HeartbeatWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .build()
                WorkManager.getInstance(appContext).enqueue(workRequest)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enqueue HeartbeatWorker", e)
            }

            if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                SentinelForegroundService.startService(appContext)
            }
        }
    }

    private fun isNetworkConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnectedOrConnecting == true
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

