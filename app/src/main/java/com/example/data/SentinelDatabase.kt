package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [DeviceEntity::class, AuditLogEntity::class, CommandEntity::class],
    version = 3,
    exportSchema = true
)
abstract class SentinelDatabase : RoomDatabase() {
    abstract fun sentinelDao(): SentinelDao

    companion object {
        @Volatile
        private var INSTANCE: SentinelDatabase? = null

        /**
         * Explicit non-destructive migration v2 -> v3:
         * 1. Drops legacy insecure plaintext `master_pin` table (PINs live exclusively as PBKDF2 hashes
         *    inside Keystore-backed SecureCredentialStore).
         * 2. Adds enrollment/provisioning/telemetry metadata columns to `devices`.
         * 3. Adds ECDSA v2 envelope fields to `commands`.
         * 4. Normalizes legacy command statuses to canonical v2 lifecycle names.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `master_pin`")

                db.execSQL("ALTER TABLE `devices` ADD COLUMN `ownerId` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `devices` ADD COLUMN `enrollmentState` TEXT NOT NULL DEFAULT 'UNENROLLED'")
                db.execSQL("ALTER TABLE `devices` ADD COLUMN `provisioningLevel` TEXT NOT NULL DEFAULT 'NOT PROVISIONED'")
                db.execSQL("ALTER TABLE `devices` ADD COLUMN `telemetryTimestamp` INTEGER NOT NULL DEFAULT 0")

                db.execSQL("ALTER TABLE `commands` ADD COLUMN `ownerId` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `commands` ADD COLUMN `issuedAt` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `commands` ADD COLUMN `expiresAt` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `commands` ADD COLUMN `nonce` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `commands` ADD COLUMN `protocolVersion` INTEGER NOT NULL DEFAULT 2")
                db.execSQL("ALTER TABLE `commands` ADD COLUMN `errorMessage` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `commands` ADD COLUMN `executedAt` INTEGER NOT NULL DEFAULT 0")

                db.execSQL("UPDATE `commands` SET `status` = 'CREATED' WHERE `status` IN ('Pending', 'Pending sync')")
                db.execSQL("UPDATE `commands` SET `status` = 'AUTHORIZED' WHERE `status` = 'Sent'")
                db.execSQL("UPDATE `commands` SET `status` = 'RECEIVED' WHERE `status` = 'Received'")
                db.execSQL("UPDATE `commands` SET `status` = 'SUCCEEDED' WHERE `status` = 'Completed'")
                db.execSQL("UPDATE `commands` SET `status` = 'FAILED' WHERE `status` = 'Failed'")
            }
        }

        fun getDatabase(context: Context): SentinelDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    SentinelDatabase::class.java,
                    "sentinel_db"
                )
                    .addMigrations(MIGRATION_2_3)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
