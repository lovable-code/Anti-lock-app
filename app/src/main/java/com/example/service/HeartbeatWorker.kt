package com.example.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.example.cloud.SentinelCloudFunctionsService
import com.example.data.AuditLogEntity
import com.example.data.SentinelDatabase
import com.example.data.SentinelRepository
import com.example.security.RoleSessionManager
import com.example.security.SentinelRole
import com.example.util.PolicyEnforcementManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class HeartbeatWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val context = applicationContext
        val channelId = "sentinel_heartbeat_worker_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val existing = mgr?.getNotificationChannel(channelId)
            if (existing == null) {
                val channel = NotificationChannel(
                    channelId,
                    "SentinelX Telemetry Sync",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Background device heartbeat and policy reconciliation"
                }
                mgr?.createNotificationChannel(channel)
            }
        }
        val notification = NotificationCompat.Builder(context, channelId)
            .setContentTitle("SentinelX Telemetry Sync")
            .setContentText("Reconciling security state and device heartbeat")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                8803,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(8803, notification)
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        Log.i("HeartbeatWorker", "WorkManager Sentinel Heartbeat initiated.")
        val context = applicationContext
        val database = SentinelDatabase.getDatabase(context)
        val repository = SentinelRepository(database.sentinelDao(), context, autoStartSync = false)

        try {
            try {
                SentinelForegroundService.startService(context)
            } catch (e: Exception) {
                Log.w("HeartbeatWorker", "Could not start ForegroundService from background: ${e.message}")
            }

            val localDeviceId = DeviceAgentManager.getLocalDeviceId(context)
            val localDevice = repository.getDeviceById(localDeviceId)
            if (localDevice != null) {
                val updatedDevice = localDevice.copy(
                    lastActiveTime = System.currentTimeMillis()
                )
                repository.updateDevice(updatedDevice, syncToCloud = true)

                // Invoke Cloud Function heartbeat when authenticated as a bound DEVICE
                val claims = RoleSessionManager.fetchCurrentSessionClaims(forceRefresh = false)
                val ownerId = claims.ownerId
                if (claims.role == SentinelRole.DEVICE &&
                    claims.deviceId == localDeviceId &&
                    !ownerId.isNullOrBlank()
                ) {
                    val telemetry = mapOf(
                        "batteryPercentage" to updatedDevice.batteryPercentage,
                        "isCharging" to updatedDevice.isCharging,
                        "latitude" to updatedDevice.latitude,
                        "longitude" to updatedDevice.longitude,
                        "locationAccuracyMeters" to updatedDevice.locationAccuracyMeters,
                        "networkStatus" to updatedDevice.networkStatus,
                        "provisioningLevel" to PolicyEnforcementManager.getProvisioningLevelLabel(context)
                    )
                    SentinelCloudFunctionsService.reportHeartbeat(
                        ownerId = ownerId,
                        deviceId = localDeviceId,
                        telemetry = telemetry
                    )
                }
            }

            val logMessage = "WorkManager Daemon Heartbeat completed and telemetry reconciled."
            repository.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = logMessage,
                    level = "INFO",
                    deviceId = localDeviceId
                )
            )

            Log.i("HeartbeatWorker", "WorkManager heartbeat completed successfully.")
            Result.success()
        } catch (e: Exception) {
            Log.e("HeartbeatWorker", "Error executing periodic heartbeat task", e)
            Result.retry()
        } finally {
            repository.stopFirestoreSync()
        }
    }
}
