package com.example.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Log
import com.example.data.DeviceEntity
import com.example.data.SentinelRepository
import com.example.security.RoleSessionManager
import com.example.security.SentinelRole
import com.example.util.DeviceHardwareFingerprintGenerator
import com.example.util.PolicyEnforcementManager
import com.example.util.SentinelDiagnosticsLogger
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.tasks.await
import java.io.File
import kotlin.math.roundToInt

/**
 * Collects genuine device telemetry with zero fabricated fallback values.
 * When any hardware/OS metric cannot be read, stores explicit sentinel markers:
 * - Numeric Int: `-1`
 * - Numeric Double: `-1.0`
 * - Numeric Float: `-1f`
 * - String: `"UNKNOWN"`
 * - Coordinates: `null`
 *
 * Also avoids uploading plaintext `androidId` or `hardwareSerial` to Firestore.
 */
class DeviceAgentManager(
    private val context: Context,
    private val repository: SentinelRepository
) {

    val thisDeviceId: String
        get() = getLocalDeviceId(context)

    suspend fun enrollOrUpdateLocalDeviceAgent(
        driftLatitude: Double? = null,
        driftLongitude: Double? = null
    ): DeviceEntity {
        val now = System.currentTimeMillis()
        val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val manufacturer = Build.MANUFACTURER ?: "UNKNOWN"
        val model = Build.MODEL ?: "UNKNOWN"
        val androidVersion = Build.VERSION.RELEASE ?: "UNKNOWN"
        val securityPatch = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Build.VERSION.SECURITY_PATCH ?: "UNKNOWN"
        } else {
            "UNKNOWN"
        }
        val provisioningLevel = PolicyEnforcementManager.getProvisioningLevelLabel(context)

        // Real Battery (-1 when unavailable)
        val (batteryPct, isCharging) = getBatteryStatus()

        // Real Network
        val network = getNetworkStatus()

        // Real Storage (-1.0 when unavailable)
        val (totalStorage, usedStorage) = getStorageInfo()

        // Real RAM (-1.0 when unavailable)
        val (totalRam, usedRam) = getRamInfo()

        // Dynamic health score (-1 if core metrics cannot be read)
        val score = calculateHealthScore(
            batteryPct = batteryPct,
            isCharging = isCharging,
            totalStorage = totalStorage,
            usedStorage = usedStorage,
            securityPatch = securityPatch
        )

        val currentDevice = repository.getDeviceById(thisDeviceId)
        val realLoc = getRealLocation()
        val finalLat = realLoc?.latitude ?: currentDevice?.latitude ?: driftLatitude
        val finalLng = realLoc?.longitude ?: currentDevice?.longitude ?: driftLongitude
        val finalAccuracy = realLoc?.accuracyMeters ?: currentDevice?.locationAccuracyMeters ?: -1f

        SentinelDiagnosticsLogger.logEnrollmentStep(
            step = "PROBING_HARDWARE",
            status = "SUCCESS",
            deviceId = thisDeviceId,
            details = mapOf(
                "model" to model,
                "mfr" to manufacturer,
                "battery" to if (batteryPct >= 0) "$batteryPct%" else "UNAVAILABLE",
                "network" to network,
                "ram" to if (totalRam > 0.0) "${usedRam}GB/${totalRam}GB" else "UNAVAILABLE",
                "storage" to if (totalStorage > 0.0) "${usedStorage}GB/${totalStorage}GB" else "UNAVAILABLE",
                "provisioning" to provisioningLevel
            ),
            context = context
        )

        val isNetworkOnline = network != "Offline" && network != "Disconnected" && network != "UNKNOWN"
        val claims = RoleSessionManager.fetchCurrentSessionClaims(forceRefresh = false)
        val ownerId = if (claims.role == SentinelRole.DEVICE) claims.ownerId.orEmpty() else currentDevice?.ownerId.orEmpty()

        val updatedDevice = if (currentDevice != null) {
            repository.updateDeviceStatsAndLocation(
                id = thisDeviceId,
                lat = finalLat,
                lng = finalLng,
                battery = batteryPct,
                isCharging = isCharging,
                network = network,
                storageTotal = totalStorage,
                storageUsed = usedStorage,
                ramTotal = totalRam,
                ramUsed = usedRam,
                healthScore = score,
                lastActiveTime = now,
                syncToCloud = false,
                accuracyMeters = finalAccuracy,
                telemetryTimestamp = now,
                provisioningLevel = provisioningLevel
            )
            repository.getDeviceById(thisDeviceId) ?: currentDevice.copy(
                latitude = finalLat,
                longitude = finalLng,
                locationAccuracyMeters = finalAccuracy,
                batteryPercentage = batteryPct,
                isCharging = isCharging,
                networkStatus = network,
                storageTotalGb = totalStorage,
                storageUsedGb = usedStorage,
                ramTotalGb = totalRam,
                ramUsedGb = usedRam,
                isOnline = isNetworkOnline,
                healthScore = score,
                lastActiveTime = now,
                telemetryTimestamp = now,
                provisioningLevel = provisioningLevel,
                ownerId = ownerId
            )
        } else {
            val localDevice = DeviceEntity(
                id = thisDeviceId,
                name = name,
                manufacturer = manufacturer,
                model = model,
                androidVersion = if (androidVersion != "UNKNOWN") "Android $androidVersion" else "UNKNOWN",
                securityPatch = securityPatch,
                batteryPercentage = batteryPct,
                isCharging = isCharging,
                networkStatus = network,
                storageTotalGb = totalStorage,
                storageUsedGb = usedStorage,
                ramTotalGb = totalRam,
                ramUsedGb = usedRam,
                isOnline = isNetworkOnline,
                lastActiveTime = now,
                healthScore = score,
                latitude = finalLat,
                longitude = finalLng,
                locationAccuracyMeters = finalAccuracy,
                isLostMode = false,
                customLostMessage = "",
                customLostContact = "",
                isLocked = PolicyEnforcementManager.isPolicyLocked(context),
                isAlarmActive = false,
                ownerId = ownerId,
                enrollmentState = if (claims.role == SentinelRole.DEVICE) "ENROLLED" else "UNENROLLED",
                provisioningLevel = provisioningLevel,
                telemetryTimestamp = now
            )
            repository.insertDevice(localDevice, syncToCloud = false)
            localDevice
        }

        // Sync ONLY bounded, rule-permitted telemetry fields when authenticated as this DEVICE.
        syncTelemetryIfAuthorized(updatedDevice, claims.role, claims.ownerId, claims.deviceId)
        return updatedDevice
    }

    private fun syncTelemetryIfAuthorized(
        device: DeviceEntity,
        role: SentinelRole,
        ownerId: String?,
        boundDeviceId: String?
    ) {
        if (role != SentinelRole.DEVICE || ownerId.isNullOrBlank() || boundDeviceId != device.id) {
            return
        }
        try {
            val db = FirebaseFirestore.getInstance()
            val telemetryUpdate = hashMapOf<String, Any?>(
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

            db.collection("users").document(ownerId)
                .collection("devices").document(device.id)
                .set(telemetryUpdate, SetOptions.merge())
                .addOnFailureListener { e ->
                    Log.w(TAG, "Telemetry Firestore sync failed: ${e.message}")
                }
        } catch (e: Exception) {
            Log.w(TAG, "Telemetry sync exception: ${e.message}")
        }
    }

    private fun getBatteryStatus(): Pair<Int, Boolean> {
        return try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = context.registerReceiver(null, filter) ?: return Pair(-1, false)
            val level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val pct = if (level >= 0 && scale > 0) ((level.toFloat() / scale.toFloat()) * 100f).roundToInt() else -1
            val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            Pair(pct, isCharging)
        } catch (_: Exception) {
            Pair(-1, false)
        }
    }

    private fun getNetworkStatus(): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "UNKNOWN"
            val activeNetwork = cm.activeNetwork ?: return "Offline"
            val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return "Disconnected"
            when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Connected"
            }
        } catch (_: Exception) {
            "UNKNOWN"
        }
    }

    private fun getStorageInfo(): Pair<Double, Double> {
        return try {
            val path: File = Environment.getDataDirectory()
            val stat = StatFs(path.path)
            val blockSize = stat.blockSizeLong
            val totalBlocks = stat.blockCountLong
            val availableBlocks = stat.availableBlocksLong
            val totalBytes = totalBlocks * blockSize
            val usedBytes = totalBytes - (availableBlocks * blockSize)
            if (totalBytes <= 0L) return Pair(-1.0, -1.0)
            val totalGb = (totalBytes.toDouble() / BYTES_PER_GB * 10.0).roundToInt() / 10.0
            val usedGb = (usedBytes.toDouble() / BYTES_PER_GB * 10.0).roundToInt() / 10.0
            Pair(totalGb, usedGb)
        } catch (_: Exception) {
            Pair(-1.0, -1.0)
        }
    }

    private fun getRamInfo(): Pair<Double, Double> {
        return try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return Pair(-1.0, -1.0)
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)
            val totalBytes = memoryInfo.totalMem
            val usedBytes = totalBytes - memoryInfo.availMem
            if (totalBytes <= 0L) return Pair(-1.0, -1.0)
            val totalGb = (totalBytes.toDouble() / BYTES_PER_GB * 10.0).roundToInt() / 10.0
            val usedGb = (usedBytes.toDouble() / BYTES_PER_GB * 10.0).roundToInt() / 10.0
            Pair(totalGb, usedGb)
        } catch (_: Exception) {
            Pair(-1.0, -1.0)
        }
    }

    private data class LocationReading(
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float
    )

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun getRealLocation(): LocationReading? {
        val now = System.currentTimeMillis()
        val isHighUrgency = PolicyEnforcementManager.isPolicyLocked(context)
        val cacheTtlMs = if (isHighUrgency) 15_000L else 60_000L
        val cached = cachedLocation
        if (cached != null && (now - cachedLocationTimestampMs) < cacheTtlMs) {
            return cached
        }
        return try {
            val hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasFine && !hasCoarse) return null

            val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)
            val priority = if (isHighUrgency && hasFine) {
                Priority.PRIORITY_HIGH_ACCURACY
            } else {
                Priority.PRIORITY_BALANCED_POWER_ACCURACY
            }
            val loc = fusedLocationClient.getCurrentLocation(priority, null).await()
                ?: fusedLocationClient.lastLocation.await()
            val resolved = loc?.let {
                LocationReading(
                    latitude = it.latitude,
                    longitude = it.longitude,
                    accuracyMeters = if (it.hasAccuracy()) it.accuracy else -1f
                )
            }
            if (resolved != null) {
                cachedLocation = resolved
                cachedLocationTimestampMs = now
            }
            resolved
        } catch (e: Exception) {
            Log.e(TAG, "Error getting location", e)
            cached
        }
    }

    fun getInstalledApps(): List<String> {
        val appNames = mutableListOf<String>()
        try {
            val pm = context.packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (app in apps) {
                if ((app.flags and ApplicationInfo.FLAG_SYSTEM) == 0) {
                    val label = pm.getApplicationLabel(app).toString()
                    if (!appNames.contains(label) && label.isNotEmpty()) {
                        appNames.add(label)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error querying packages", e)
        }
        return appNames.take(50)
    }

    companion object {
        private const val TAG = "DeviceAgentManager"
        private const val BYTES_PER_GB = 1024.0 * 1024.0 * 1024.0

        @Volatile
        private var cachedLocation: LocationReading? = null

        @Volatile
        private var cachedLocationTimestampMs: Long = 0L

        fun calculateHealthScore(
            batteryPct: Int,
            isCharging: Boolean,
            totalStorage: Double,
            usedStorage: Double,
            securityPatch: String
        ): Int {
            if (batteryPct < 0 && totalStorage <= 0.0) return -1
            var score = 100
            if (batteryPct in 0..19 && !isCharging) score -= 10
            if (totalStorage > 0.0 && usedStorage >= 0.0 && usedStorage / totalStorage > 0.9) score -= 15
            if (securityPatch.startsWith("2023") || securityPatch.startsWith("2024")) score -= 15
            return score.coerceIn(0, 100)
        }

        fun getLocalDeviceId(context: Context): String {
            return DeviceHardwareFingerprintGenerator.generateOrGetDeviceId(context)
        }
    }
}
