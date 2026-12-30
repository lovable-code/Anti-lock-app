package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SentinelDao {
    // Devices
    @Query("SELECT * FROM devices ORDER BY lastActiveTime DESC")
    fun getAllDevicesFlow(): Flow<List<DeviceEntity>>

    @Query("SELECT * FROM devices WHERE id = :id")
    suspend fun getDeviceById(id: String): DeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDevice(device: DeviceEntity)

    @Update
    suspend fun updateDevice(device: DeviceEntity)

    @Query("DELETE FROM devices WHERE id = :id")
    suspend fun deleteDeviceById(id: String)

    @Query(
        """
        UPDATE devices SET
            latitude = :lat,
            longitude = :lng,
            locationAccuracyMeters = :accuracyMeters,
            batteryPercentage = :battery,
            isCharging = :isCharging,
            networkStatus = :network,
            storageTotalGb = :storageTotal,
            storageUsedGb = :storageUsed,
            ramTotalGb = :ramTotal,
            ramUsedGb = :ramUsed,
            healthScore = :healthScore,
            lastActiveTime = :lastActiveTime,
            telemetryTimestamp = :telemetryTimestamp,
            provisioningLevel = :provisioningLevel
        WHERE id = :id
        """
    )
    suspend fun updateDeviceStatsAndLocation(
        id: String,
        lat: Double?,
        lng: Double?,
        accuracyMeters: Float,
        battery: Int,
        isCharging: Boolean,
        network: String,
        storageTotal: Double,
        storageUsed: Double,
        ramTotal: Double,
        ramUsed: Double,
        healthScore: Int,
        lastActiveTime: Long,
        telemetryTimestamp: Long,
        provisioningLevel: String
    )

    // Audit Logs
    @Query("SELECT * FROM audit_logs ORDER BY timestamp DESC")
    fun getAllAuditLogsFlow(): Flow<List<AuditLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAuditLog(log: AuditLogEntity)

    @Query("DELETE FROM audit_logs")
    suspend fun clearAllAuditLogs()

    // Commands
    @Query("SELECT * FROM commands ORDER BY timestamp DESC")
    fun getAllCommandsFlow(): Flow<List<CommandEntity>>

    @Query("SELECT * FROM commands WHERE commandId = :commandId")
    suspend fun getCommandById(commandId: String): CommandEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCommand(command: CommandEntity)

    @Update
    suspend fun updateCommand(command: CommandEntity)

    @Query("UPDATE commands SET status = :status WHERE commandId = :commandId")
    suspend fun updateCommandStatus(commandId: String, status: String)

    @Query(
        """
        UPDATE commands SET
            status = :status,
            executedAt = :executedAt,
            errorMessage = :errorMessage
        WHERE commandId = :commandId
        """
    )
    suspend fun updateCommandLifecycle(
        commandId: String,
        status: String,
        executedAt: Long,
        errorMessage: String
    )

    @Query("SELECT * FROM commands WHERE status IN ('CREATED', 'AUTHORIZED', 'DELIVERED') ORDER BY timestamp ASC")
    suspend fun getPendingCommands(): List<CommandEntity>

    @Query(
        "SELECT * FROM commands WHERE status IN ('CREATED', 'AUTHORIZED', 'DELIVERED') AND targetDeviceId = :deviceId ORDER BY timestamp ASC"
    )
    suspend fun getPendingCommandsForDevice(deviceId: String): List<CommandEntity>
}
