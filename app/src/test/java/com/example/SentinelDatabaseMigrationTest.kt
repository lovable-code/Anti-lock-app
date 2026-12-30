package com.example

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.SentinelDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SentinelDatabaseMigrationTest {

    @Test
    fun `MIGRATION_2_3 drops master_pin, adds v3 columns, and normalizes legacy command statuses`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dbName = "migration_test_v2_to_v3.db"
        context.deleteDatabase(dbName)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE `devices` (
                                `id` TEXT NOT NULL, `name` TEXT NOT NULL, `manufacturer` TEXT NOT NULL,
                                `model` TEXT NOT NULL, `androidVersion` TEXT NOT NULL, `securityPatch` TEXT NOT NULL,
                                `batteryPercentage` INTEGER NOT NULL, `isCharging` INTEGER NOT NULL,
                                `networkStatus` TEXT NOT NULL, `storageTotalGb` REAL NOT NULL,
                                `storageUsedGb` REAL NOT NULL, `ramTotalGb` REAL NOT NULL, `ramUsedGb` REAL NOT NULL,
                                `isOnline` INTEGER NOT NULL, `lastActiveTime` INTEGER NOT NULL,
                                `healthScore` INTEGER NOT NULL, `latitude` REAL, `longitude` REAL,
                                `locationAccuracyMeters` REAL NOT NULL, `isLostMode` INTEGER NOT NULL,
                                `customLostMessage` TEXT NOT NULL, `customLostContact` TEXT NOT NULL,
                                `isLocked` INTEGER NOT NULL, `isAlarmActive` INTEGER NOT NULL,
                                PRIMARY KEY(`id`)
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE `commands` (
                                `commandId` TEXT NOT NULL, `type` TEXT NOT NULL, `targetDeviceId` TEXT NOT NULL,
                                `senderId` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `payloadJson` TEXT NOT NULL,
                                `status` TEXT NOT NULL, `signature` TEXT NOT NULL, PRIMARY KEY(`commandId`)
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            "CREATE TABLE `master_pin` (`id` INTEGER NOT NULL, `pinHash` TEXT NOT NULL, `isBiometricsEnabled` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "INSERT INTO `commands` VALUES ('c1', 'LOCK_DEVICE', 'd1', 'u1', 1000, '{}', 'Pending', '')"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )

        val db = helper.writableDatabase
        SentinelDatabase.MIGRATION_2_3.migrate(db)

        // 1. master_pin table must be dropped
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='master_pin'").use { cursor ->
            assertFalse("master_pin table must be dropped in v3 migration", cursor.moveToFirst())
        }

        // 2. Legacy command status 'Pending' normalized to 'CREATED'
        db.query("SELECT status, protocolVersion FROM commands WHERE commandId='c1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("CREATED", cursor.getString(0))
            assertEquals(2, cursor.getInt(1))
        }

        // 3. New device columns exist
        val deviceCols = mutableSetOf<String>()
        db.query("PRAGMA table_info(`devices`)").use { cursor ->
            while (cursor.moveToNext()) {
                deviceCols.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
        }
        assertTrue(deviceCols.contains("ownerId"))
        assertTrue(deviceCols.contains("enrollmentState"))
        assertTrue(deviceCols.contains("provisioningLevel"))
        assertTrue(deviceCols.contains("telemetryTimestamp"))

        helper.close()
        context.deleteDatabase(dbName)
    }
}
