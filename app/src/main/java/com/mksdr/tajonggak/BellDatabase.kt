package com.mksdr.tajonggak

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal class BellTypeConverters {
    @TypeConverter
    fun fromFailureReason(reason: ScheduleFailureReason): Int = reason.storageCode

    @TypeConverter
    fun toFailureReason(code: Int): ScheduleFailureReason =
        ScheduleFailureReason.fromStorageCode(code)
}

internal val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `bells_new` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `hour` INTEGER NOT NULL,
                `minute` INTEGER NOT NULL,
                `daysMask` INTEGER NOT NULL,
                `isEnabled` INTEGER NOT NULL,
                `triggerAtMillis` INTEGER,
                `revision` INTEGER NOT NULL,
                `failureReason` INTEGER NOT NULL,
                `pendingTriggerAtMillis` INTEGER
            )
            """.trimIndent()
        )
        // Legacy v1 stored permission and non-permission failures in one boolean.
        // Map unknown v1 failures to SCHEDULER_ERROR so permission recovery never enables them unexpectedly.
        db.execSQL(
            """
            INSERT INTO `bells_new` (
                `id`, `name`, `hour`, `minute`, `daysMask`,
                `isEnabled`, `triggerAtMillis`, `revision`,
                `failureReason`, `pendingTriggerAtMillis`
            )
            SELECT
                `id`, `name`, `hour`, `minute`, `daysMask`,
                `isEnabled`, `triggerAtMillis`, `revision`,
                CASE
                    WHEN `isEnabled` = 0 AND `scheduleFailed` != 0 THEN ${ScheduleFailureReason.SCHEDULER_ERROR.storageCode}
                    ELSE ${ScheduleFailureReason.NONE.storageCode}
                END,
                NULL
            FROM `bells`
            """.trimIndent()
        )
        db.execSQL("DROP TABLE `bells`")
        db.execSQL("ALTER TABLE `bells_new` RENAME TO `bells`")
    }
}

internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `audio_assets` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `storageKey` TEXT NOT NULL,
                `mimeType` TEXT,
                `originalDurationMillis` INTEGER NOT NULL,
                `startOffsetMillis` INTEGER NOT NULL,
                `playbackDurationMillis` INTEGER NOT NULL,
                `fileSizeBytes` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_audio_assets_storageKey` ON `audio_assets` (`storageKey`)"
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `bells_new` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `hour` INTEGER NOT NULL,
                `minute` INTEGER NOT NULL,
                `daysMask` INTEGER NOT NULL,
                `isEnabled` INTEGER NOT NULL,
                `triggerAtMillis` INTEGER,
                `revision` INTEGER NOT NULL,
                `failureReason` INTEGER NOT NULL,
                `pendingTriggerAtMillis` INTEGER,
                `audioAssetId` INTEGER,
                `volume` INTEGER NOT NULL,
                FOREIGN KEY(`audioAssetId`) REFERENCES `audio_assets`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `bells_new` (
                `id`, `name`, `hour`, `minute`, `daysMask`,
                `isEnabled`, `triggerAtMillis`, `revision`,
                `failureReason`, `pendingTriggerAtMillis`,
                `audioAssetId`, `volume`
            )
            SELECT
                `id`, `name`, `hour`, `minute`, `daysMask`,
                `isEnabled`, `triggerAtMillis`, `revision`,
                `failureReason`, `pendingTriggerAtMillis`,
                NULL, $DEFAULT_BELL_VOLUME
            FROM `bells`
            """.trimIndent()
        )
        db.execSQL("DROP TABLE `bells`")
        db.execSQL("ALTER TABLE `bells_new` RENAME TO `bells`")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_bells_audioAssetId` ON `bells` (`audioAssetId`)"
        )
    }
}

@Database(entities = [BellEntity::class, AudioAssetEntity::class], version = 3, exportSchema = true)
@TypeConverters(BellTypeConverters::class)
internal abstract class BellDatabase : RoomDatabase() {
    abstract fun bells(): BellDao
    abstract fun audioAssets(): AudioAssetDao
}
