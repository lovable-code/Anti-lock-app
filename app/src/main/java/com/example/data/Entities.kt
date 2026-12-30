package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "devices")
data class DeviceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val securityPatch: String,
    val batteryPercentage: Int, // -1 = UNAVAILABLE
    val isCharging: Boolean,
    val networkStatus: String, // "Wi-Fi", "Cellular", "Offline", "UNKNOWN"
    val storageTotalGb: Double, // -1.0 = UNAVAILABLE
    val storageUsedGb: Double, // -1.0 = UNAVAILABLE
    val ramTotalGb: Double, // -1.0 = UNAVAILABLE
    val ramUsedGb: Double, // -1.0 = UNAVAILABLE
    val isOnline: Boolean,
    val lastActiveTime: Long,
    val healthScore: Int, // 0..100, -1 = UNAVAILABLE
    val latitude: Double? = null,
    val longitude: Double? = null,
    val locationAccuracyMeters: Float, // -1f = UNAVAILABLE
    val isLostMode: Boolean,
    val customLostMessage: String = "",
    val customLostContact: String = "",
    val isLocked: Boolean = false,
    val isAlarmActive: Boolean = false,
    val ownerId: String = "",
    val enrollmentState: String = "UNENROLLED", // UNENROLLED, ENROLLED, REVOKED
    val provisioningLevel: String = "NOT PROVISIONED", // DEVICE OWNER, DEVICE ADMIN (LIMITED), NOT PROVISIONED
    val telemetryTimestamp: Long = 0L
)

@Entity(tableName = "audit_logs")
data class AuditLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val message: String,
    val level: String, // "INFO", "WARNING", "CRITICAL"
    val deviceId: String
)

@Entity(tableName = "commands")
data class CommandEntity(
    @PrimaryKey val commandId: String,
    val type: String,
    val targetDeviceId: String,
    val senderId: String,
    val timestamp: Long,
    val payloadJson: String,
    val status: String, // CREATED, AUTHORIZED, DELIVERED, RECEIVED, VERIFYING, EXECUTING, SUCCEEDED, FAILED, EXPIRED, REJECTED
    val signature: String,
    val ownerId: String = "",
    val issuedAt: Long = 0L,
    val expiresAt: Long = 0L,
    val nonce: String = "",
    val protocolVersion: Int = 2,
    val errorMessage: String = "",
    val executedAt: Long = 0L
)
