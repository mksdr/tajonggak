package com.mksdr.tajonggak

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.SyncFailedException
import java.nio.file.Files
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AudioAssetRepositoryUnitTest {
    private lateinit var tempDir: File
    private lateinit var audioAssetDao: InMemoryAudioAssetDao
    private lateinit var bellDao: InMemoryBellDao
    private lateinit var transactionRunner: FakeTransactionRunner
    private lateinit var fileStore: AudioFileStore
    private lateinit var probe: FakeAudioMetadataProbe
    private lateinit var repository: AudioAssetRepository
    private lateinit var bellRepository: BellRepository
    private var nowEpochMillis = 1_700_000_000_000L
    private var nowTime = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("audio-asset-unit-test-").toFile()
        audioAssetDao = InMemoryAudioAssetDao()
        bellDao = InMemoryBellDao()
        transactionRunner = FakeTransactionRunner(audioAssetDao, bellDao)
        fileStore = AudioFileStore(File(tempDir, AUDIO_ASSETS_DIRECTORY))
        probe = FakeAudioMetadataProbe()
        repository = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = fileStore,
            metadataProbe = probe,
            nowMillis = { nowEpochMillis }
        )
        bellRepository = BellRepository(bellDao, FakeBellAlarmScheduler()) { nowTime }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun failedTransactionRestoresExactBellSnapshot() = runBlocking {
        val original = BellEntity(name = "첫 종소리", hour = 8, minute = 0, daysMask = 0)
        val first = original.copy(id = bellDao.insert(original))
        val secondBell = original.copy(name = "둘째 종소리")
        val second = secondBell.copy(id = bellDao.insert(secondBell))
        val failure = IOException("transaction failed")

        val thrown = runCatching {
            transactionRunner.runInTransaction<Unit> {
                bellDao.update(first.copy(name = "변경된 종소리"))
                bellDao.delete(second.id)
                bellDao.insert(original.copy(name = "롤백될 종소리"))
                throw failure
            }
        }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(listOf(first, second), bellDao.observeAll().first())
        assertEquals(second.id + 1, bellDao.insert(original.copy(name = "새 종소리")))
    }

    @Test
    fun importCopiesStreamValidatesMetadataAppliesDefaultClipAndPersists() = runBlocking {
        // Large multi-chunk stream (> 64KB) verifies streaming copy.
        val payload = ByteArray(96 * 1024) { (it % 251).toByte() }
        probe.result = AudioProbeResult.Valid(durationMillis = 12_500L, mimeType = " Audio/MPEG; charset=utf-8 ")

        val result = repository.import("  학교 종소리  ") { ByteArrayInputStream(payload) }
        val asset = (result as AudioAssetResult.Success).value

        assertEquals("학교 종소리", asset.name)
        assertTrue(isValidStorageKey(asset.storageKey))
        assertFalse(asset.storageKey.contains("학교"))
        assertEquals("audio/mpeg", asset.mimeType)
        assertEquals(12_500L, asset.originalDurationMillis)
        assertEquals(0L, asset.startOffsetMillis)
        assertEquals(5_000L, asset.playbackDurationMillis)
        assertEquals(payload.size.toLong(), asset.fileSizeBytes)
        assertEquals(nowEpochMillis, asset.createdAt)
        assertEquals(nowEpochMillis, asset.updatedAt)
        assertEquals(listOf(asset), repository.assets.first())

        val availability = repository.resolveReadableFile(asset)
        val readable = availability as AudioFileAvailability.Readable
        assertEquals(payload.size.toLong(), readable.fileSizeBytes)
        assertArrayEquals(payload, readable.file.readBytes())
        assertEquals(listOf(readable.file), fileStore.listStoredFiles())
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())

        // Short audio (< 5s) defaults playbackDurationMillis to originalDurationMillis.
        nowEpochMillis += 1_000L
        probe.result = AudioProbeResult.Valid(durationMillis = 1_800L, mimeType = "audio/wav")
        val shortAsset = (repository.import("짧은 종") { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }
            as AudioAssetResult.Success).value
        assertEquals(0L, shortAsset.startOffsetMillis)
        assertEquals(1_800L, shortAsset.playbackDurationMillis)
    }

    @Test
    fun renameAndClipEditValidateBoundsIncludingFiveMinuteLimit() = runBlocking {
        probe.result = AudioProbeResult.Valid(durationMillis = 600_000L, mimeType = "audio/mp4")
        val imported = (repository.import("긴 음원") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value

        assertEquals(AudioAssetResult.Failure(AudioAssetError.BlankName), repository.rename(imported.id, "   "))
        assertEquals(AudioAssetResult.Failure(AudioAssetError.AssetNotFound), repository.rename(999L, "없는 음원"))

        nowEpochMillis += 500L
        val renamed = (repository.rename(imported.id, "  모의고사 종  ") as AudioAssetResult.Success).value
        assertEquals("모의고사 종", renamed.name)
        assertEquals(nowEpochMillis, renamed.updatedAt)

        // Exact 5-minute cap succeeds.
        nowEpochMillis += 500L
        val atLimit = (repository.updateClip(imported.id, startOffsetMillis = 10_000L, playbackDurationMillis = 300_000L)
            as AudioAssetResult.Success).value
        assertEquals(10_000L, atLimit.startOffsetMillis)
        assertEquals(300_000L, atLimit.playbackDurationMillis)

        // 300,100ms exceeds 5-minute cap and is rejected without modifying DB.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.PlaybackDurationExceedsLimit(300_000L)),
            repository.updateClip(imported.id, startOffsetMillis = 0L, playbackDurationMillis = 300_100L)
        )
        assertEquals(atLimit, repository.find(imported.id))

        // Invalid start, misaligned edit step, or exceeding original duration rejected.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.NegativeStartOffset),
            repository.updateClip(imported.id, startOffsetMillis = -100L, playbackDurationMillis = 5_000L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep),
            repository.updateClip(imported.id, startOffsetMillis = 150L, playbackDurationMillis = 5_000L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep),
            repository.updateClip(imported.id, startOffsetMillis = 0L, playbackDurationMillis = 5_050L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.ClipExceedsOriginalDuration),
            repository.updateClip(imported.id, startOffsetMillis = 590_000L, playbackDurationMillis = 20_000L)
        )
    }

    @Test
    fun importRollsBackTempAndFinalFilesOnSourceReadProbeStorageAndDbFailures() = runBlocking {
        // 1. Blank name fails before opening source or writing files.
        var opened = false
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.BlankName),
            repository.import("   ") {
                opened = true
                ByteArrayInputStream(byteArrayOf(1))
            }
        )
        assertFalse(opened)
        assertTrue(fileStore.listStoredFiles().isEmpty())

        // 2. Source open failures.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.SourceUnreadable),
            repository.import("열기 실패1") { null }
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.SourceUnreadable),
            repository.import("열기 실패2") { throw SecurityException("Permission denied") }
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.SourceUnreadable),
            repository.import("열기 실패3") { throw FileNotFoundException("Gone") }
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())

        // 3. Stream read failure mid-copy cleans up temp file.
        val failingReadStream = object : InputStream() {
            private var emitted = 0
            override fun read(): Int = if (emitted++ < 64) 7 else throw IOException("Broken pipe")
        }
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.SourceUnreadable),
            repository.import("복사 실패") { failingReadStream }
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())

        // 4. Empty stream maps to CorruptedAudio and cleans up temp file.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.CorruptedAudio),
            repository.import("빈 파일") { ByteArrayInputStream(ByteArray(0)) }
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())

        // 5. Metadata probe rejections clean up temp file.
        probe.result = AudioProbeResult.UnsupportedFormat
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.UnsupportedFormat),
            repository.import("미지원 형식") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())

        probe.result = AudioProbeResult.CorruptedAudio
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.CorruptedAudio),
            repository.import("손상 오디오") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())

        // 5b. Probe throwing exceptions maps to Failure instead of escaping and rolls back temp file.
        probe.onProbe = { throw IOException("Read error during probe") }
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.IoFailure),
            repository.import("프로브 IO 오류") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())

        probe.onProbe = { throw IllegalStateException("Unexpected decoder exception") }
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.CorruptedAudio),
            repository.import("프로브 예외") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        probe.onProbe = null
        assertTrue(fileStore.listStoredFiles().isEmpty())

        // 5c. fsync failure propagates storage error while recognized unsupported-sync error succeeds.
        probe.result = AudioProbeResult.Valid(durationMillis = 5_000L, mimeType = "audio/mpeg")
        val failingSyncStore = AudioFileStore(
            baseDir = File(tempDir, AUDIO_ASSETS_DIRECTORY),
            syncOutput = { throw SyncFailedException("Hardware write-back I/O error") }
        )
        val failingSyncRepo = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = failingSyncStore,
            metadataProbe = probe
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.IoFailure),
            failingSyncRepo.import("동기화 실패") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        assertTrue(failingSyncStore.listStoredFiles().isEmpty())

        val enospcSyncStore = AudioFileStore(
            baseDir = File(tempDir, AUDIO_ASSETS_DIRECTORY),
            syncOutput = { throw IOException("fsync failed: ENOSPC (No space left on device)") }
        )
        val enospcSyncRepo = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = enospcSyncStore,
            metadataProbe = probe
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InsufficientStorage),
            enospcSyncRepo.import("동기화 용량 부족") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        assertTrue(enospcSyncStore.listStoredFiles().isEmpty())

        val unsupportedSyncStore = AudioFileStore(
            baseDir = File(tempDir, AUDIO_ASSETS_DIRECTORY),
            syncOutput = { throw IOException("fsync failed: EINVAL (Invalid argument)") }
        )
        val unsupportedSyncRepo = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = unsupportedSyncStore,
            metadataProbe = probe
        )
        val syncedAsset = (unsupportedSyncRepo.import("fsync 미지원") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value
        assertEquals(AudioAssetResult.Success(AudioAssetDeletion(syncedAsset, 0)), unsupportedSyncRepo.delete(syncedAsset.id))
        assertTrue(unsupportedSyncStore.listStoredFiles().isEmpty())

        // 6. Insufficient storage (ENOSPC) during file copy maps cleanly and removes temp file.
        val enospcStore = AudioFileStore(
            baseDir = File(tempDir, AUDIO_ASSETS_DIRECTORY),
            streamCopier = { _, output ->
                output.write(byteArrayOf(1, 2, 3))
                throw AudioStorageWriteException(IOException("write failed: ENOSPC (No space left on device)"))
            }
        )
        val enospcRepo = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = enospcStore,
            metadataProbe = probe
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InsufficientStorage),
            enospcRepo.import("용량 부족") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        )
        assertTrue(enospcStore.listStoredFiles().isEmpty())
        assertTrue(enospcStore.snapshotActiveFileNames().isEmpty())

        // 7. DB insert failure rolls back the already-promoted final file!
        probe.result = AudioProbeResult.Valid(durationMillis = 5_000L, mimeType = "audio/mpeg")
        audioAssetDao.failOnInsert = { RuntimeException("SQLite insert failed") }
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.DatabaseFailure),
            repository.import("DB 실패") { ByteArrayInputStream(byteArrayOf(9, 8, 7)) }
        )
        assertTrue(fileStore.listStoredFiles().isEmpty())
        assertTrue(audioAssetDao.getAll().isEmpty())
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())

        // 8. DB insert ENOSPC / disk full maps to InsufficientStorage and rolls back final file.
        audioAssetDao.failOnInsert = { RuntimeException("database or disk is full") }
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InsufficientStorage),
            repository.import("DB 용량 부족") { ByteArrayInputStream(byteArrayOf(9, 8, 7)) }
        )
        audioAssetDao.failOnInsert = null
        assertTrue(fileStore.listStoredFiles().isEmpty())
        assertTrue(audioAssetDao.getAll().isEmpty())
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())
    }

    @Test
    fun importCancellationAtCopyProbeOrDbInsertRollsBackFilesAndRows() = runBlocking {
        // 1. Cancel during streaming copy.
        val copyStarted = CompletableDeferred<Unit>()
        val releaseCopy = CompletableDeferred<Unit>()
        val slowStore = AudioFileStore(
            baseDir = File(tempDir, AUDIO_ASSETS_DIRECTORY),
            streamCopier = { input, output ->
                output.write(input.readBytes())
                copyStarted.complete(Unit)
                releaseCopy.await()
                4L
            }
        )
        val slowRepo = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = slowStore,
            metadataProbe = probe
        )
        val copyJob = async {
            slowRepo.import("복사 취소") { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }
        }
        withTimeout(5_000) { copyStarted.await() }
        assertEquals(1, slowStore.listStoredFiles().size)
        copyJob.cancel()
        var copyCancelled = false
        try {
            copyJob.await()
        } catch (_: CancellationException) {
            copyCancelled = true
        }
        assertTrue(copyCancelled)
        assertTrue(slowStore.listStoredFiles().isEmpty())
        assertTrue(slowStore.snapshotActiveFileNames().isEmpty())

        // 2. Cancel during metadata probe.
        val probeStarted = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        probe.onProbe = {
            probeStarted.complete(Unit)
            releaseProbe.await()
        }
        val probeJob = async {
            repository.import("검증 취소") { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }
        }
        withTimeout(5_000) { probeStarted.await() }
        assertEquals(1, fileStore.listStoredFiles().size)
        probeJob.cancel()
        var probeCancelled = false
        try {
            probeJob.await()
        } catch (_: CancellationException) {
            probeCancelled = true
        }
        probe.onProbe = null
        assertTrue(probeCancelled)
        assertTrue(fileStore.listStoredFiles().isEmpty())
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())

        // 3. Cancel during DB insert (even if row was inserted right before CancellationException):
        // cleans up both the DB row and promoted final file!
        audioAssetDao.onInsertAfterStore = {
            throw CancellationException("Cancelled right after commit")
        }
        var insertCancelled = false
        try {
            repository.import("DB 취소") { ByteArrayInputStream(byteArrayOf(5, 6, 7)) }
        } catch (_: CancellationException) {
            insertCancelled = true
        } finally {
            audioAssetDao.onInsertAfterStore = null
        }
        assertTrue(insertCancelled)
        assertTrue(audioAssetDao.getAll().isEmpty())
        assertTrue(fileStore.listStoredFiles().isEmpty())
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())
    }

    @Test
    fun importCancellationUnblocksBlockedInputStreamReadAndRollsBackPromptly() = runBlocking {
        val readEntered = CompletableDeferred<Unit>()
        val closedFlag = AtomicBoolean(false)
        val unblockLatch = CountDownLatch(1)
        val blockingStream = object : InputStream() {
            override fun read(): Int {
                readEntered.complete(Unit)
                return try {
                    unblockLatch.await(10, TimeUnit.SECONDS)
                    if (closedFlag.get()) throw IOException("Stream closed")
                    -1
                } catch (_: InterruptedException) {
                    throw IOException("Interrupted")
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int = read()

            override fun close() {
                closedFlag.set(true)
                unblockLatch.countDown()
            }
        }

        val job = async(Dispatchers.Default) {
            repository.import("블로킹 스트림 취소") { blockingStream }
        }
        withTimeout(5_000) { readEntered.await() }
        job.cancel()
        var cancelled = false
        try {
            withTimeout(5_000) { job.await() }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue(closedFlag.get())
        assertTrue(fileStore.listStoredFiles().isEmpty())
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())
    }

    @Test
    fun resolveReadableFileDetectsMissingCorruptedAndInvalidKeys() = runBlocking {
        val imported = (repository.import("정상 음원") { ByteArrayInputStream(byteArrayOf(10, 20, 30)) }
            as AudioAssetResult.Success).value

        val readable = repository.resolveReadableFileById(imported.id) as AudioFileAvailability.Readable
        assertEquals(3L, readable.fileSizeBytes)

        // Truncated to 0 bytes -> UnreadableOrCorrupted.
        readable.file.writeBytes(ByteArray(0))
        assertEquals(
            AudioFileAvailability.UnreadableOrCorrupted,
            repository.resolveReadableFile(imported.storageKey)
        )

        // Missing file (e.g., after cloud backup restore) -> Missing, and delete still succeeds cleanly!
        assertTrue(readable.file.delete())
        assertEquals(AudioFileAvailability.Missing, repository.resolveReadableFile(imported))
        assertEquals(AudioFileAvailability.Missing, repository.resolveReadableFileById(imported.id))

        val deleted = (repository.delete(imported.id) as AudioAssetResult.Success).value
        assertEquals(imported.id, deleted.asset.id)
        assertNull(repository.find(imported.id))

        // Invalid / traversal storage keys.
        assertEquals(AudioFileAvailability.InvalidStorageKey, repository.resolveReadableFile("../etc/passwd"))
        assertEquals(AudioFileAvailability.InvalidStorageKey, repository.resolveReadableFile("dir/file.audio"))
        assertEquals(AudioFileAvailability.InvalidStorageKey, repository.resolveReadableFile("temp.tmp"))
        assertEquals(AudioFileAvailability.Missing, repository.resolveReadableFileById(999L))
    }

    @Test
    fun cleanupOrphanFilesDeletesStaleFilesWithoutRacingActiveImports() = runBlocking {
        // Seed one committed asset.
        val committed = (repository.import("보존 음원") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value

        val dir = File(tempDir, AUDIO_ASSETS_DIRECTORY)
        val staleTemp = File(dir, "import_crashed.tmp").apply { writeBytes(byteArrayOf(9, 9)) }
        val orphanAudio = File(dir, "asset_orphan123.audio").apply { writeBytes(byteArrayOf(8, 8)) }

        // Race 1: Import A pauses during probe while its .tmp file is on disk.
        val probeEntered = CompletableDeferred<Unit>()
        val probeResume = CompletableDeferred<Unit>()
        probe.onProbe = {
            probeEntered.complete(Unit)
            probeResume.await()
        }
        val importAJob = async {
            repository.import("진행 중 A") { ByteArrayInputStream(byteArrayOf(4, 5, 6)) }
        }
        withTimeout(5_000) { probeEntered.await() }

        val firstCleanup = repository.cleanupOrphanFiles()
        assertEquals(1, firstCleanup.deletedTempFiles)
        assertEquals(1, firstCleanup.deletedOrphanFiles)
        assertEquals(1, firstCleanup.skippedActiveFiles)
        assertFalse(staleTemp.exists())
        assertFalse(orphanAudio.exists())

        probeResume.complete(Unit)
        val assetA = (importAJob.await() as AudioAssetResult.Success).value
        probe.onProbe = null
        assertTrue(repository.resolveReadableFile(committed) is AudioFileAvailability.Readable)
        assertTrue(repository.resolveReadableFile(assetA) is AudioFileAvailability.Readable)

        // Race 2: Import B promotes temp -> final, then pauses BEFORE DB insert commits!
        val insertEntered = CompletableDeferred<Unit>()
        val insertResume = CompletableDeferred<Unit>()
        audioAssetDao.onInsertBeforeStore = {
            insertEntered.complete(Unit)
            insertResume.await()
        }
        val importBJob = async {
            repository.import("진행 중 B") { ByteArrayInputStream(byteArrayOf(7, 8, 9)) }
        }
        withTimeout(5_000) { insertEntered.await() }

        // Cleanup runs while Import B's promoted final file is on disk but NOT yet in DB!
        val secondCleanup = repository.cleanupOrphanFiles()
        assertEquals(0, secondCleanup.deletedTempFiles)
        assertEquals(0, secondCleanup.deletedOrphanFiles)
        assertEquals(1, secondCleanup.skippedActiveFiles)

        insertResume.complete(Unit)
        val assetB = (importBJob.await() as AudioAssetResult.Success).value
        audioAssetDao.onInsertBeforeStore = null

        assertTrue(repository.resolveReadableFile(assetB) is AudioFileAvailability.Readable)
        assertEquals(3, fileStore.listStoredFiles().size)
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())
    }

    @Test
    fun multipleBellsShareSingleAssetAndDeletingAssetResetsReferencesToDefault() = runBlocking {
        val asset1 = (repository.import("1교시 종") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value
        val asset2 = (repository.import("점심 종") { ByteArrayInputStream(byteArrayOf(4, 5, 6)) }
            as AudioAssetResult.Success).value

        val bell1 = bellRepository.add("1교시", 8, 40, setOf(DayOfWeek.MONDAY), audioAssetId = asset1.id, volume = 80)
        val bell2 = bellRepository.add("2교시", 9, 40, setOf(DayOfWeek.MONDAY), audioAssetId = asset1.id, volume = 0)
        val bell3 = bellRepository.add("3교시", 10, 40, emptySet(), audioAssetId = asset1.id, volume = 100)
        val otherBell = bellRepository.add("점심", 12, 30, emptySet(), audioAssetId = asset2.id, volume = 65)

        // Only 2 files on disk even though 3 bells share asset1.
        assertEquals(2, fileStore.listStoredFiles().size)
        assertEquals(3, repository.referencingBellCount(asset1.id))
        assertEquals(listOf(bell1, bell2, bell3), repository.referencingBells(asset1.id))
        assertEquals(1, repository.referencingBellCount(asset2.id))

        // Delete asset1: all referencing bells reset to audioAssetId = null while preserving volume & schedule.
        val deletion = (repository.delete(asset1.id) as AudioAssetResult.Success).value
        assertEquals(asset1, deletion.asset)
        assertEquals(3, deletion.clearedBellCount)
        assertNull(repository.find(asset1.id))
        assertEquals(AudioFileAvailability.Missing, repository.resolveReadableFile(asset1.storageKey))

        val reloadedBell1 = checkNotNull(bellDao.find(bell1.id))
        val reloadedBell2 = checkNotNull(bellDao.find(bell2.id))
        val reloadedBell3 = checkNotNull(bellDao.find(bell3.id))
        val reloadedOther = checkNotNull(bellDao.find(otherBell.id))

        assertNull(reloadedBell1.audioAssetId)
        assertEquals(80, reloadedBell1.volume)
        assertTrue(reloadedBell1.isEnabled)

        assertNull(reloadedBell2.audioAssetId)
        assertEquals(0, reloadedBell2.volume)

        assertNull(reloadedBell3.audioAssetId)
        assertEquals(100, reloadedBell3.volume)

        assertEquals(asset2.id, reloadedOther.audioAssetId)
        assertEquals(65, reloadedOther.volume)
        assertTrue(repository.resolveReadableFile(asset2) is AudioFileAvailability.Readable)
    }

    @Test
    fun deleteTransactionFailureRollsBackBellReferencesAndKeepsAudioFile() = runBlocking {
        val asset = (repository.import("실패 테스트") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value
        val bell = bellRepository.add("아침", 8, 0, emptySet(), audioAssetId = asset.id, volume = 50)

        audioAssetDao.failOnDelete = { RuntimeException("Simulated DB delete failure") }
        val result = repository.delete(asset.id)
        audioAssetDao.failOnDelete = null

        assertEquals(AudioAssetResult.Failure(AudioAssetError.DatabaseFailure), result)
        assertEquals(asset, repository.find(asset.id))
        assertEquals(asset.id, checkNotNull(bellDao.find(bell.id)).audioAssetId)
        assertTrue(repository.resolveReadableFile(asset) is AudioFileAvailability.Readable)
    }

    @Test
    fun deleteRestoresDatabaseStateWhenPhysicalFileDeletionFails() = runBlocking {
        val failingDeleteStore = AudioFileStore(
            baseDir = File(tempDir, AUDIO_ASSETS_DIRECTORY),
            deleteTargetFile = { AudioFileDeleteResult.Failed }
        )
        val repo = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = failingDeleteStore,
            metadataProbe = probe,
            nowMillis = { nowEpochMillis }
        )
        val asset = (repo.import("삭제 실패 음원") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value
        val bell1 = bellRepository.add("1교시", 8, 40, emptySet(), audioAssetId = asset.id, volume = 70)
        val bell2 = bellRepository.add("2교시", 9, 40, emptySet(), audioAssetId = asset.id, volume = 25)

        val result = repo.delete(asset.id)
        assertEquals(AudioAssetResult.Failure(AudioAssetError.IoFailure), result)

        // Both the asset row (with original ID) and bell references are restored!
        assertEquals(asset, repo.find(asset.id))
        assertEquals(asset.id, checkNotNull(bellDao.find(bell1.id)).audioAssetId)
        assertEquals(70, checkNotNull(bellDao.find(bell1.id)).volume)
        assertEquals(asset.id, checkNotNull(bellDao.find(bell2.id)).audioAssetId)
        assertEquals(25, checkNotNull(bellDao.find(bell2.id)).volume)
        assertTrue(repo.resolveReadableFile(asset) is AudioFileAvailability.Readable)
        assertTrue(failingDeleteStore.snapshotActiveFileNames().isEmpty())
    }

    @Test
    fun deleteAbortsBeforeMutationWhenCancelledWhileWaitingForLock() = runBlocking {
        val delegate = Mutex()
        val reachedBellLock = CompletableDeferred<Unit>()
        val sharedLock = object : Mutex by delegate {
            override suspend fun lock(owner: Any?) {
                if (delegate.isLocked) {
                    reachedBellLock.complete(Unit)
                }
                delegate.lock(owner)
            }
        }
        val lockedRepo = AudioAssetRepository(
            audioAssetDao = audioAssetDao,
            bellDao = bellDao,
            transactionRunner = transactionRunner,
            fileStore = fileStore,
            metadataProbe = probe,
            bellMutationLock = sharedLock,
            ioDispatcher = Dispatchers.Unconfined,
            nowMillis = { nowEpochMillis }
        )
        val asset = (lockedRepo.import("취소 대상 음원") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value
        val bell = bellRepository.add("아침", 8, 0, emptySet(), audioAssetId = asset.id, volume = 80)

        // Hold bellMutationLock, run delete until it genuinely suspends on bellMutationLock, then cancel.
        delegate.lock()
        val deleteJob = async(start = CoroutineStart.UNDISPATCHED) {
            lockedRepo.delete(asset.id)
        }
        assertTrue(reachedBellLock.isCompleted)
        assertTrue(deleteJob.isActive)

        deleteJob.cancel()
        delegate.unlock()

        var cancelled = false
        try {
            deleteJob.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(asset, lockedRepo.find(asset.id))
        assertEquals(asset.id, checkNotNull(bellDao.find(bell.id)).audioAssetId)
        assertTrue(lockedRepo.resolveReadableFile(asset) is AudioFileAvailability.Readable)
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())
    }

    @Test
    fun bellRepositoryPreservesAndValidatesAudioAssetIdAndVolume() = runBlocking {
        val asset = (repository.import("테스트 음원") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value

        // Default add keeps system default (null) and volume 100.
        val defaultBell = bellRepository.add("기본 종", 8, 0, emptySet())
        assertNull(defaultBell.audioAssetId)
        assertEquals(DEFAULT_BELL_VOLUME, defaultBell.volume)

        // Custom audio & 0% mute volume allowed.
        val customBell = bellRepository.add("무음 커스텀", 8, 10, setOf(DayOfWeek.TUESDAY), audioAssetId = asset.id, volume = 0)
        assertEquals(asset.id, customBell.audioAssetId)
        assertEquals(0, customBell.volume)

        // Legacy 5-arg update preserves existing audioAssetId and volume!
        val legacyUpdated = checkNotNull(
            bellRepository.update(customBell.id, "이름만 수정", 8, 20, setOf(DayOfWeek.WEDNESDAY))
        ).bell
        assertEquals("이름만 수정", legacyUpdated.name)
        assertEquals(asset.id, legacyUpdated.audioAssetId)
        assertEquals(0, legacyUpdated.volume)

        // Explicit 7-arg update can clear audioAssetId back to system default and change volume.
        val clearedUpdated = checkNotNull(
            bellRepository.update(customBell.id, "기본음 복귀", 8, 30, emptySet(), audioAssetId = null, volume = 45)
        ).bell
        assertNull(clearedUpdated.audioAssetId)
        assertEquals(45, clearedUpdated.volume)

        // 6-arg update assigning or clearing audioAssetId preserves the bell's saved volume!
        val reassigned = checkNotNull(
            bellRepository.update(customBell.id, "음원만 변경", 8, 35, emptySet(), audioAssetId = asset.id)
        ).bell
        assertEquals(asset.id, reassigned.audioAssetId)
        assertEquals(45, reassigned.volume)

        val clearedPreservingVolume = checkNotNull(
            bellRepository.update(customBell.id, "기본음만 복귀", 8, 40, emptySet(), audioAssetId = null)
        ).bell
        assertNull(clearedPreservingVolume.audioAssetId)
        assertEquals(45, clearedPreservingVolume.volume)

        // Invalid volumes rejected with IllegalArgumentException.
        for (invalidVolume in listOf(-1, 101)) {
            var addRejected = false
            try {
                bellRepository.add("잘못된 음량", 9, 0, emptySet(), volume = invalidVolume)
            } catch (_: IllegalArgumentException) {
                addRejected = true
            }
            assertTrue("Expected add() to reject volume=$invalidVolume", addRejected)

            var updateRejected = false
            try {
                bellRepository.update(customBell.id, "잘못된 음량", 9, 0, emptySet(), audioAssetId = null, volume = invalidVolume)
            } catch (_: IllegalArgumentException) {
                updateRejected = true
            }
            assertTrue("Expected update() to reject volume=$invalidVolume", updateRejected)
        }
    }

    @Test
    fun stagedImportSupportsPreviewCommitValidationRetryDiscardAndOrphanProtection() = runBlocking {
        val payload = byteArrayOf(11, 22, 33, 44, 55)
        probe.result = AudioProbeResult.Valid(durationMillis = 15_000L, mimeType = "audio/mpeg")

        // 1. Stage import keeps temp file active without inserting into DB yet.
        val staged = (repository.stageImport("  예비령  ") { ByteArrayInputStream(payload) }
            as AudioAssetResult.Success).value
        assertEquals("예비령", staged.suggestedName)
        assertEquals(15_000L, staged.originalDurationMillis)
        assertEquals(AudioClip(0L, 5_000L), staged.defaultClip)
        assertTrue(staged.previewFile.exists())
        assertTrue(audioAssetDao.getAll().isEmpty())

        // Orphan cleanup skips active staged temp file while cleaning unrelated stale files.
        val dir = File(tempDir, AUDIO_ASSETS_DIRECTORY)
        val staleTemp = File(dir, "import_old.tmp").apply { writeBytes(byteArrayOf(1)) }
        val cleanup = repository.cleanupOrphanFiles()
        assertEquals(1, cleanup.deletedTempFiles)
        assertEquals(1, cleanup.skippedActiveFiles)
        assertFalse(staleTemp.exists())
        assertTrue(staged.previewFile.exists())

        // Validation errors on commit do NOT close or delete the staged temp file.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.BlankName),
            repository.commitStagedImport(staged, "   ", 0L, 5_000L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.ClipExceedsOriginalDuration),
            repository.commitStagedImport(staged, "예비령", 12_000L, 5_000L)
        )
        assertTrue(staged.previewFile.exists())
        assertFalse(staged.session.closed)

        // Valid commit promotes temp -> final, persists edited clip, and releases active tracking.
        val committed = (repository.commitStagedImport(staged, "1교시 예비령", 2_500L, 8_000L)
            as AudioAssetResult.Success).value
        assertEquals("1교시 예비령", committed.name)
        assertEquals(2_500L, committed.startOffsetMillis)
        assertEquals(8_000L, committed.playbackDurationMillis)
        assertFalse(staged.previewFile.exists())
        assertTrue(staged.session.closed)
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())
        val readable = repository.resolveReadableFile(committed) as AudioFileAvailability.Readable
        assertArrayEquals(payload, readable.file.readBytes())

        // 2. Discard staged import removes temp file immediately without touching DB.
        val discarded = (repository.stageImport("   ") { ByteArrayInputStream(byteArrayOf(9, 8)) }
            as AudioAssetResult.Success).value
        assertEquals(DEFAULT_IMPORTED_AUDIO_NAME, discarded.suggestedName)
        assertTrue(discarded.previewFile.exists())
        repository.discardStagedImport(discarded)
        assertFalse(discarded.previewFile.exists())
        assertTrue(discarded.session.closed)
        assertEquals(1, audioAssetDao.getAll().size)
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())

        // 3. DB insert failure during commit rolls back promoted final file cleanly.
        val stagedForFailure = (repository.stageImport("실패 커밋") { ByteArrayInputStream(byteArrayOf(7, 7)) }
            as AudioAssetResult.Success).value
        audioAssetDao.failOnInsert = { RuntimeException("Simulated DB failure") }
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.DatabaseFailure),
            repository.commitStagedImport(stagedForFailure, "실패 커밋", 0L, 5_000L)
        )
        audioAssetDao.failOnInsert = null
        assertFalse(stagedForFailure.previewFile.exists())
        assertTrue(stagedForFailure.session.closed)
        assertEquals(1, fileStore.listStoredFiles().size)
        assertTrue(fileStore.snapshotActiveFileNames().isEmpty())
    }
}
