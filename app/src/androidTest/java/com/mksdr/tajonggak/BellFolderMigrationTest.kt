package com.mksdr.tajonggak

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BellFolderMigrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun migrationFromVersion3PreservesBellsAndAudioAndStartsUnclassified() = runBlocking {
        val context = instrumentation.targetContext
        val databaseName = "folder-migration-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(databaseName)
        val asset = AudioAssetEntity(
            id = 8L,
            name = "학교 종",
            storageKey = "asset_school.audio",
            mimeType = "audio/wav",
            originalDurationMillis = 31_000L,
            startOffsetMillis = 100L,
            playbackDurationMillis = 900L,
            fileSizeBytes = 2000L,
            createdAt = 100L,
            updatedAt = 200L
        )
        val bells = listOf(
            BellEntity(1, "활성", 8, 0, 1, true, 1_000L, 9L, audioAssetId = asset.id, volume = 63),
            BellEntity(2, "비활성", 9, 1, 2, revision = 12L, volume = 0),
            BellEntity(
                3, "권한 대기", 10, 2, 4, revision = 15L,
                failureReason = ScheduleFailureReason.PERMISSION_DENIED,
                pendingTriggerAtMillis = 2_000L,
                audioAssetId = asset.id,
                volume = 27
            ),
            BellEntity(
                4, "예약 실패", 11, 3, 0, revision = 17L,
                failureReason = ScheduleFailureReason.SCHEDULER_ERROR
            )
        )
        try {
            file.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(file, null).use { sqlite ->
                createVersion3Schema(sqlite)
                sqlite.execSQL(
                    "INSERT INTO audio_assets VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>(
                        asset.id, asset.name, asset.storageKey, asset.mimeType, asset.originalDurationMillis,
                        asset.startOffsetMillis, asset.playbackDurationMillis, asset.fileSizeBytes,
                        asset.createdAt, asset.updatedAt
                    )
                )
                for (bell in bells) {
                    sqlite.execSQL(
                        "INSERT INTO bells VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        arrayOf<Any?>(
                            bell.id, bell.name, bell.hour, bell.minute, bell.daysMask, if (bell.isEnabled) 1 else 0,
                            bell.triggerAtMillis, bell.revision, bell.failureReason.storageCode,
                            bell.pendingTriggerAtMillis, bell.audioAssetId, bell.volume
                        )
                    )
                }
                sqlite.version = 3
            }

            val db = Room.databaseBuilder(context, BellDatabase::class.java, databaseName)
                .addMigrations(MIGRATION_3_4)
                .build()
            try {
                val migratedBells = db.bells().observeAll().first()
                val contents = BellFolderRepository(db.bellFolders()).contents.first()
                assertEquals(bells, migratedBells)
                assertEquals(asset, db.audioAssets().find(asset.id))
                assertTrue(contents.folders.isEmpty())
                assertTrue(contents.folderByBellId.isEmpty())
                val migratedItems = migratedBells.map { it.toItem() }
                assertEquals(migratedItems, contents.bellsIn(null, migratedItems))
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    private fun createVersion3Schema(sqlite: SQLiteDatabase) {
        val schema = instrumentation.context.assets.open("${BellDatabase::class.java.name}/3.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val tableName = entity.getString("tableName")
            sqlite.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", tableName))
            val indices = entity.getJSONArray("indices")
            for (j in 0 until indices.length()) {
                sqlite.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", tableName))
            }
        }
        val setupQueries = schema.getJSONArray("setupQueries")
        for (i in 0 until setupQueries.length()) {
            sqlite.execSQL(setupQueries.getString(i))
        }
    }
}
