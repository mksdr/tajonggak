package com.mksdr.tajonggak

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

@RunWith(AndroidJUnit4::class)
class AudioAssetStorageInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "audio-storage-test-${UUID.randomUUID()}.db"
    private lateinit var storageRoot: File
    private lateinit var db: BellDatabase
    private lateinit var fileStore: AudioFileStore
    private lateinit var audioRepo: AudioAssetRepository
    private lateinit var bellRepo: BellRepository
    private val now = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")

    private val alarms = object : AlarmScheduler {
        override fun canSchedule() = true
        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long) = ScheduleResult.SCHEDULED
        override fun cancel(id: Long, revision: Long) = Unit
    }

    @Before
    fun setUp() {
        storageRoot = File(context.cacheDir, "audio-storage-test-${UUID.randomUUID()}")
        storageRoot.mkdirs()
        openDb()
    }

    private fun openDb() {
        db = Room.databaseBuilder(context, BellDatabase::class.java, dbName)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        fileStore = AudioFileStore(File(storageRoot, AUDIO_ASSETS_DIRECTORY))
        audioRepo = AudioAssetRepository(
            audioAssetDao = db.audioAssets(),
            bellDao = db.bells(),
            transactionRunner = RoomDatabaseTransactionRunner(db),
            fileStore = fileStore,
            metadataProbe = AndroidAudioMetadataProbe(),
            uriOpener = ContentResolverAudioUriOpener(context.contentResolver)
        )
        bellRepo = BellRepository(db.bells(), alarms) { now }
    }

    private fun reopenDb() {
        db.close()
        openDb()
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
        storageRoot.deleteRecursively()
    }

    @Test
    fun realWavImportUpdateReopenAndTransactionalDeleteWorkEndToEnd() = runBlocking {
        val wavBytes = generatePcmWav(durationMillis = 1_500, sampleRate = 8_000)

        val imported = (audioRepo.import("  학교 시험 종  ") { ByteArrayInputStream(wavBytes) }
            as AudioAssetResult.Success).value
        assertEquals("학교 시험 종", imported.name)
        assertTrue(isValidStorageKey(imported.storageKey))
        assertTrue(imported.originalDurationMillis in 1_400L..1_600L)
        assertEquals(0L, imported.startOffsetMillis)
        assertEquals(imported.originalDurationMillis, imported.playbackDurationMillis)
        assertEquals(wavBytes.size.toLong(), imported.fileSizeBytes)
        assertTrue(imported.mimeType?.startsWith("audio/") == true)

        val readable = audioRepo.resolveReadableFile(imported) as AudioFileAvailability.Readable
        assertEquals(wavBytes.size.toLong(), readable.fileSizeBytes)

        // Update name and clip segment, then reopen DB to confirm persistence.
        val updated = (audioRepo.update(
            id = imported.id,
            name = "1교시 시작 종",
            startOffsetMillis = 200L,
            playbackDurationMillis = 1_000L
        ) as AudioAssetResult.Success).value
        assertEquals("1교시 시작 종", updated.name)
        assertEquals(200L, updated.startOffsetMillis)
        assertEquals(1_000L, updated.playbackDurationMillis)

        // Link two bells to the same asset with different volumes (including 0% mute).
        val firstBell = bellRepo.add("1교시", 8, 40, setOf(DayOfWeek.MONDAY), audioAssetId = imported.id, volume = 85)
        val secondBell = bellRepo.add("2교시", 9, 40, emptySet(), audioAssetId = imported.id, volume = 0)

        reopenDb()

        assertEquals(listOf(updated), audioRepo.assets.first())
        assertEquals(2, audioRepo.referencingBellCount(imported.id))
        assertEquals(listOf(firstBell, secondBell), audioRepo.referencingBells(imported.id))
        assertEquals(1, fileStore.listStoredFiles().size)

        // Delete asset: resets referencing bells to null and deletes the internal file.
        val deletion = (audioRepo.delete(imported.id) as AudioAssetResult.Success).value
        assertEquals(2, deletion.clearedBellCount)

        reopenDb()

        assertNull(audioRepo.find(imported.id))
        assertTrue(fileStore.listStoredFiles().isEmpty())
        assertEquals(AudioFileAvailability.Missing, audioRepo.resolveReadableFile(imported.storageKey))

        val firstReloaded = checkNotNull(db.bells().find(firstBell.id))
        val secondReloaded = checkNotNull(db.bells().find(secondBell.id))
        assertNull(firstReloaded.audioAssetId)
        assertEquals(85, firstReloaded.volume)
        assertNull(secondReloaded.audioAssetId)
        assertEquals(0, secondReloaded.volume)
    }

    @Test
    fun directAssetDeletionTriggersSqliteForeignKeySetNull() = runBlocking {
        val wavBytes = generatePcmWav(durationMillis = 600, sampleRate = 8_000)
        val asset = (audioRepo.import("FK 검증 음원") { ByteArrayInputStream(wavBytes) }
            as AudioAssetResult.Success).value
        val bell = bellRepo.add("종소리", 9, 0, emptySet(), audioAssetId = asset.id, volume = 60)

        // Delete audio_assets row directly without calling bellDao.clearAudioAssetReference().
        assertEquals(1, db.audioAssets().deleteById(asset.id))

        val reloaded = checkNotNull(db.bells().find(bell.id))
        assertNull(reloaded.audioAssetId)
        assertEquals(60, reloaded.volume)
    }

    @Test
    fun androidProbeRejectsFakeExtensionTextCorruptedAndEmptyStreamsWithRollback() = runBlocking {
        // Plain text disguised as an MP3 must be rejected and leave no temp/final files.
        val textResult = audioRepo.import("fake.mp3") {
            ByteArrayInputStream("This is plain text, not an audio file.".toByteArray())
        }
        assertEquals(AudioAssetResult.Failure(AudioAssetError.UnsupportedFormat), textResult)
        assertTrue(fileStore.listStoredFiles().isEmpty())
        assertTrue(audioRepo.getAll().isEmpty())

        // Truncated WAV header must be rejected and leave no files.
        val truncatedWav = generatePcmWav(durationMillis = 500, sampleRate = 8_000).copyOf(24)
        val truncatedResult = audioRepo.import("손상 WAV") { ByteArrayInputStream(truncatedWav) }
        assertTrue(
            truncatedResult == AudioAssetResult.Failure(AudioAssetError.UnsupportedFormat) ||
                truncatedResult == AudioAssetResult.Failure(AudioAssetError.CorruptedAudio)
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())

        // Empty stream maps to CorruptedAudio and leaves no files.
        val emptyResult = audioRepo.import("빈 파일") { ByteArrayInputStream(ByteArray(0)) }
        assertEquals(AudioAssetResult.Failure(AudioAssetError.CorruptedAudio), emptyResult)
        assertTrue(fileStore.listStoredFiles().isEmpty())
    }

    @Test
    fun importFromUriCopiesThroughContentResolverAndIgnoresExternalFilename() = runBlocking {
        val externalDir = File(storageRoot, "external_source").apply { mkdirs() }
        // Misleading extension (.mp3 for WAV bytes) and spaces/parentheses in source filename.
        val externalSource = File(externalDir, "외부 원본 (테스트).mp3").apply {
            writeBytes(generatePcmWav(durationMillis = 1_200, sampleRate = 8_000))
        }

        val imported = (audioRepo.importFromUri("URI 가져오기 종", Uri.fromFile(externalSource))
            as AudioAssetResult.Success).value

        assertEquals("URI 가져오기 종", imported.name)
        assertTrue(isValidStorageKey(imported.storageKey))
        assertFalse(imported.storageKey.contains("외부"))
        assertFalse(imported.storageKey.endsWith(".mp3"))
        assertTrue(imported.originalDurationMillis in 1_100L..1_300L)
        assertEquals(externalSource.length(), imported.fileSizeBytes)

        // Internal copy stays readable even if the original external file is deleted.
        assertTrue(externalSource.delete())
        val availability = audioRepo.resolveReadableFile(imported)
        assertTrue(availability is AudioFileAvailability.Readable)
    }

    @Test
    fun deleteRestoresRoomAssetAndBellReferencesWhenFileDeletionFails() = runBlocking {
        val failingFileStore = AudioFileStore(
            baseDir = File(storageRoot, AUDIO_ASSETS_DIRECTORY),
            deleteTargetFile = { AudioFileDeleteResult.Failed }
        )
        val failingAudioRepo = AudioAssetRepository(
            audioAssetDao = db.audioAssets(),
            bellDao = db.bells(),
            transactionRunner = RoomDatabaseTransactionRunner(db),
            fileStore = failingFileStore,
            metadataProbe = AndroidAudioMetadataProbe()
        )
        val wavBytes = generatePcmWav(durationMillis = 800, sampleRate = 8_000)
        val asset = (failingAudioRepo.import("삭제 복구 WAV") { ByteArrayInputStream(wavBytes) }
            as AudioAssetResult.Success).value
        val bell = bellRepo.add("종소리", 8, 0, emptySet(), audioAssetId = asset.id, volume = 55)

        val result = failingAudioRepo.delete(asset.id)
        assertEquals(AudioAssetResult.Failure(AudioAssetError.IoFailure), result)

        reopenDb()
        assertEquals(asset, audioRepo.find(asset.id))
        val reloadedBell = checkNotNull(db.bells().find(bell.id))
        assertEquals(asset.id, reloadedBell.audioAssetId)
        assertEquals(55, reloadedBell.volume)
        assertTrue(audioRepo.resolveReadableFile(asset) is AudioFileAvailability.Readable)
    }

    @Test
    fun orphanCleanupAndMissingFileDetectionWorkWithRealRoomAndStorage() = runBlocking {
        val wavBytes = generatePcmWav(durationMillis = 800, sampleRate = 8_000)
        val asset = (audioRepo.import("정상 WAV") { ByteArrayInputStream(wavBytes) }
            as AudioAssetResult.Success).value

        val dir = File(storageRoot, AUDIO_ASSETS_DIRECTORY)
        val crashTemp = File(dir, "import_crashed_session.tmp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val orphanFile = File(dir, "asset_orphan_999.audio").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val cleanup = audioRepo.cleanupOrphanFiles()
        assertEquals(1, cleanup.deletedTempFiles)
        assertEquals(1, cleanup.deletedOrphanFiles)
        assertEquals(0, cleanup.skippedActiveFiles)
        assertFalse(crashTemp.exists())
        assertFalse(orphanFile.exists())
        assertTrue(audioRepo.resolveReadableFileById(asset.id) is AudioFileAvailability.Readable)

        // Simulate cloud backup restore: DB record exists, internal audio file is missing.
        val readable = audioRepo.resolveReadableFile(asset) as AudioFileAvailability.Readable
        assertTrue(readable.file.delete())
        assertEquals(AudioFileAvailability.Missing, audioRepo.resolveReadableFileById(asset.id))

        // Deleting an asset with a missing file succeeds cleanly without throwing.
        val deletion = audioRepo.delete(asset.id)
        assertTrue(deletion is AudioAssetResult.Success)
        assertNull(audioRepo.find(asset.id))
    }

    @Test
    fun backupRulesExcludeAudioAssetsFromCloudBackupButKeepDeviceTransfer() {
        val fullBackupExcludes = mutableListOf<Pair<String?, String?>>()
        context.resources.getXml(R.xml.backup_rules).use { parser ->
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "exclude") {
                    fullBackupExcludes += parser.getAttributeValue(null, "domain") to
                        parser.getAttributeValue(null, "path")
                }
                event = parser.next()
            }
        }
        assertTrue(
            "Expected backup_rules.xml to exclude file/audio_assets/",
            fullBackupExcludes.contains("file" to "$AUDIO_ASSETS_DIRECTORY/")
        )

        val cloudExcludes = mutableListOf<Pair<String?, String?>>()
        val deviceTransferExcludes = mutableListOf<Pair<String?, String?>>()
        var section: String? = null
        context.resources.getXml(R.xml.data_extraction_rules).use { parser ->
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "cloud-backup", "device-transfer" -> section = parser.name
                        "exclude" -> {
                            val entry = parser.getAttributeValue(null, "domain") to
                                parser.getAttributeValue(null, "path")
                            when (section) {
                                "cloud-backup" -> cloudExcludes += entry
                                "device-transfer" -> deviceTransferExcludes += entry
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "cloud-backup" || parser.name == "device-transfer") {
                            section = null
                        }
                    }
                }
                event = parser.next()
            }
        }
        assertTrue(
            "Expected data_extraction_rules.xml cloud-backup to exclude file/audio_assets/",
            cloudExcludes.contains("file" to "$AUDIO_ASSETS_DIRECTORY/")
        )
        assertFalse(
            "Expected data_extraction_rules.xml device-transfer NOT to exclude file/audio_assets/",
            deviceTransferExcludes.contains("file" to "$AUDIO_ASSETS_DIRECTORY/")
        )
    }

    private fun generatePcmWav(durationMillis: Int, sampleRate: Int): ByteArray {
        val numSamples = (sampleRate * durationMillis) / 1_000
        val dataSize = numSamples * 2 // 16-bit mono PCM
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM subchunk size
            putShort(1) // AudioFormat = PCM
            putShort(1) // NumChannels = Mono
            putInt(sampleRate)
            putInt(sampleRate * 2) // ByteRate
            putShort(2) // BlockAlign
            putShort(16) // BitsPerSample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        val frequencyHz = 440.0
        for (i in 0 until numSamples) {
            val angle = 2.0 * PI * i * frequencyHz / sampleRate
            val sample = (sin(angle) * 16_000.0).toInt().toShort()
            pcm.putShort(sample)
        }
        return ByteArrayOutputStream(44 + dataSize).apply {
            write(header)
            write(pcm.array())
        }.toByteArray()
    }
}
