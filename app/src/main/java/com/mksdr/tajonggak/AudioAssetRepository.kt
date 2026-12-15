package com.mksdr.tajonggak

import android.content.ContentResolver
import android.net.Uri
import android.util.Log
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val DEFAULT_IMPORTED_AUDIO_NAME = "가져온 음원"

internal data class StagedAudioImport(
    internal val session: AudioImportSession,
    val suggestedName: String,
    val mimeType: String?,
    val originalDurationMillis: Long,
    val defaultClip: AudioClip,
    val fileSizeBytes: Long
) {
    val previewFile: File
        get() = session.tempFile
}

internal interface DatabaseTransactionRunner {
    suspend fun <T> runInTransaction(block: suspend () -> T): T
}

internal class RoomDatabaseTransactionRunner(
    private val database: RoomDatabase
) : DatabaseTransactionRunner {
    override suspend fun <T> runInTransaction(block: suspend () -> T): T =
        database.withTransaction(block)
}

internal fun interface AudioInputSource {
    fun open(): InputStream?
}

internal fun interface AudioUriOpener {
    fun open(uri: Uri): InputStream?
}

internal class ContentResolverAudioUriOpener(
    private val contentResolver: ContentResolver
) : AudioUriOpener {
    override fun open(uri: Uri): InputStream? = contentResolver.openInputStream(uri)
}

internal class AudioAssetRepository(
    private val audioAssetDao: AudioAssetDao,
    private val bellDao: BellDao,
    private val transactionRunner: DatabaseTransactionRunner,
    private val fileStore: AudioFileStore,
    private val metadataProbe: AudioMetadataProbe,
    private val uriOpener: AudioUriOpener? = null,
    private val bellMutationLock: Mutex? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val onPlaybackFileUnavailable: (assetId: Long, availability: AudioFileAvailability) -> Unit = { assetId, availability ->
        Log.w(
            "AudioAssetRepository",
            "사용자 지정 음원 파일을 읽을 수 없습니다 (assetId=$assetId, availability=$availability)."
        )
    }
) {
    private val mutationMutex = Mutex()
    private val cleanupMutex = Mutex()

    val assets: Flow<List<AudioAsset>> = audioAssetDao.observeAll()
        .map { rows -> rows.map { it.toModel() } }
        .distinctUntilChanged()

    suspend fun getAll(): List<AudioAsset> = withContext(ioDispatcher) {
        audioAssetDao.getAll().map { it.toModel() }
    }

    suspend fun find(id: Long): AudioAsset? = withContext(ioDispatcher) {
        audioAssetDao.find(id)?.toModel()
    }

    suspend fun findByStorageKey(storageKey: String): AudioAsset? = withContext(ioDispatcher) {
        audioAssetDao.findByStorageKey(storageKey)?.toModel()
    }

    suspend fun importFromUri(name: String, uri: Uri): AudioAssetResult<AudioAsset> {
        val opener = uriOpener ?: return AudioAssetResult.Failure(AudioAssetError.SourceUnreadable)
        return import(name) { opener.open(uri) }
    }

    suspend fun stageImportFromUri(
        suggestedName: String,
        uri: Uri
    ): AudioAssetResult<StagedAudioImport> {
        val opener = uriOpener ?: return AudioAssetResult.Failure(AudioAssetError.SourceUnreadable)
        return stageImport(suggestedName) { opener.open(uri) }
    }

    suspend fun stageImport(
        suggestedName: String,
        source: AudioInputSource
    ): AudioAssetResult<StagedAudioImport> = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        val session = try {
            fileStore.beginImport()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return@withContext AudioAssetResult.Failure(mapStorageError(error))
        }

        var stagedSuccess = false
        try {
            val inputStream = try {
                source.open()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return@withContext AudioAssetResult.Failure(mapSourceOpenError(error))
            } ?: return@withContext AudioAssetResult.Failure(AudioAssetError.SourceUnreadable)

            val fileSizeBytes = try {
                inputStream.use { stream ->
                    fileStore.copyToTempFile(session, stream)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: AudioSourceReadException) {
                return@withContext AudioAssetResult.Failure(AudioAssetError.SourceUnreadable)
            } catch (error: AudioStorageWriteException) {
                return@withContext AudioAssetResult.Failure(mapStorageError(error))
            } catch (error: IOException) {
                return@withContext AudioAssetResult.Failure(mapStorageError(error))
            }

            if (fileSizeBytes <= 0L) {
                return@withContext AudioAssetResult.Failure(AudioAssetError.CorruptedAudio)
            }

            currentCoroutineContext().ensureActive()
            val probe = try {
                metadataProbe.probe(session.tempFile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                return@withContext AudioAssetResult.Failure(mapStorageError(error))
            } catch (error: Exception) {
                return@withContext AudioAssetResult.Failure(
                    if (isInsufficientStorageError(error)) {
                        AudioAssetError.InsufficientStorage
                    } else {
                        AudioAssetError.CorruptedAudio
                    }
                )
            }
            val metadata = when (probe) {
                is AudioProbeResult.Valid -> probe
                AudioProbeResult.UnsupportedFormat ->
                    return@withContext AudioAssetResult.Failure(AudioAssetError.UnsupportedFormat)
                AudioProbeResult.CorruptedAudio ->
                    return@withContext AudioAssetResult.Failure(AudioAssetError.CorruptedAudio)
            }

            val defaultClip = when (val clipResult = calculateDefaultAudioClip(metadata.durationMillis)) {
                is AudioAssetResult.Success -> clipResult.value
                is AudioAssetResult.Failure ->
                    return@withContext AudioAssetResult.Failure(AudioAssetError.CorruptedAudio)
            }

            currentCoroutineContext().ensureActive()
            stagedSuccess = true
            AudioAssetResult.Success(
                StagedAudioImport(
                    session = session,
                    suggestedName = suggestedName.trim().ifEmpty { DEFAULT_IMPORTED_AUDIO_NAME },
                    mimeType = normalizeAudioMimeType(metadata.mimeType),
                    originalDurationMillis = metadata.durationMillis,
                    defaultClip = defaultClip,
                    fileSizeBytes = fileSizeBytes
                )
            )
        } finally {
            if (!stagedSuccess) {
                withContext(NonCancellable) {
                    fileStore.rollbackImport(session)
                }
            }
        }
    }

    suspend fun commitStagedImport(
        staged: StagedAudioImport,
        name: String,
        startOffsetMillis: Long,
        playbackDurationMillis: Long
    ): AudioAssetResult<AudioAsset> {
        val validName = when (val result = validateAudioAssetName(name)) {
            is AudioAssetResult.Success -> result.value
            is AudioAssetResult.Failure -> return result
        }
        val clip = when (
            val result = validateAudioClip(
                originalDurationMillis = staged.originalDurationMillis,
                startOffsetMillis = startOffsetMillis,
                playbackDurationMillis = playbackDurationMillis
            )
        ) {
            is AudioAssetResult.Success -> result.value
            is AudioAssetResult.Failure -> return result
        }
        return withContext(ioDispatcher) {
            currentCoroutineContext().ensureActive()
            val session = staged.session
            if (session.closed || !session.tempFile.exists()) {
                return@withContext AudioAssetResult.Failure(AudioAssetError.MissingFile)
            }

            var committed = false
            try {
                try {
                    fileStore.promoteToFinal(session)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    return@withContext AudioAssetResult.Failure(mapStorageError(error))
                }

                val timestamp = nowMillis()
                val entity = AudioAssetEntity(
                    name = validName,
                    storageKey = session.storageKey,
                    mimeType = staged.mimeType,
                    originalDurationMillis = staged.originalDurationMillis,
                    startOffsetMillis = clip.startOffsetMillis,
                    playbackDurationMillis = clip.playbackDurationMillis,
                    fileSizeBytes = staged.fileSizeBytes,
                    createdAt = timestamp,
                    updatedAt = timestamp
                )

                currentCoroutineContext().ensureActive()
                val insertedId = try {
                    audioAssetDao.insert(entity)
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        cleanupInsertedRowByStorageKey(session.storageKey)
                    }
                    throw cancelled
                } catch (error: Exception) {
                    return@withContext AudioAssetResult.Failure(
                        if (isInsufficientStorageError(error)) {
                            AudioAssetError.InsufficientStorage
                        } else {
                            AudioAssetError.DatabaseFailure
                        }
                    )
                }

                committed = true
                AudioAssetResult.Success(entity.copy(id = insertedId).toModel())
            } finally {
                withContext(NonCancellable) {
                    if (committed) {
                        fileStore.finishImport(session)
                    } else {
                        fileStore.rollbackImport(session)
                    }
                }
            }
        }
    }

    suspend fun discardStagedImport(staged: StagedAudioImport) {
        withContext(ioDispatcher + NonCancellable) {
            fileStore.rollbackImport(staged.session)
        }
    }

    suspend fun import(
        name: String,
        source: AudioInputSource
    ): AudioAssetResult<AudioAsset> {
        val validName = when (val result = validateAudioAssetName(name)) {
            is AudioAssetResult.Success -> result.value
            is AudioAssetResult.Failure -> return result
        }

        return withContext(ioDispatcher) {
            currentCoroutineContext().ensureActive()
            val session = try {
                fileStore.beginImport()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return@withContext AudioAssetResult.Failure(mapStorageError(error))
            }

            var committed = false
            try {
                val inputStream = try {
                    source.open()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    return@withContext AudioAssetResult.Failure(mapSourceOpenError(error))
                } ?: return@withContext AudioAssetResult.Failure(AudioAssetError.SourceUnreadable)

                val fileSizeBytes = try {
                    inputStream.use { stream ->
                        fileStore.copyToTempFile(session, stream)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: AudioSourceReadException) {
                    return@withContext AudioAssetResult.Failure(AudioAssetError.SourceUnreadable)
                } catch (error: AudioStorageWriteException) {
                    return@withContext AudioAssetResult.Failure(mapStorageError(error))
                } catch (error: IOException) {
                    return@withContext AudioAssetResult.Failure(mapStorageError(error))
                }

                if (fileSizeBytes <= 0L) {
                    return@withContext AudioAssetResult.Failure(AudioAssetError.CorruptedAudio)
                }

                currentCoroutineContext().ensureActive()
                val probe = try {
                    metadataProbe.probe(session.tempFile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: IOException) {
                    return@withContext AudioAssetResult.Failure(mapStorageError(error))
                } catch (error: Exception) {
                    return@withContext AudioAssetResult.Failure(
                        if (isInsufficientStorageError(error)) {
                            AudioAssetError.InsufficientStorage
                        } else {
                            AudioAssetError.CorruptedAudio
                        }
                    )
                }
                val metadata = when (probe) {
                    is AudioProbeResult.Valid -> probe
                    AudioProbeResult.UnsupportedFormat ->
                        return@withContext AudioAssetResult.Failure(AudioAssetError.UnsupportedFormat)
                    AudioProbeResult.CorruptedAudio ->
                        return@withContext AudioAssetResult.Failure(AudioAssetError.CorruptedAudio)
                }

                val defaultClip = when (val clipResult = calculateDefaultAudioClip(metadata.durationMillis)) {
                    is AudioAssetResult.Success -> clipResult.value
                    is AudioAssetResult.Failure ->
                        return@withContext AudioAssetResult.Failure(AudioAssetError.CorruptedAudio)
                }

                currentCoroutineContext().ensureActive()
                try {
                    fileStore.promoteToFinal(session)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    return@withContext AudioAssetResult.Failure(mapStorageError(error))
                }

                val timestamp = nowMillis()
                val entity = AudioAssetEntity(
                    name = validName,
                    storageKey = session.storageKey,
                    mimeType = normalizeAudioMimeType(metadata.mimeType),
                    originalDurationMillis = metadata.durationMillis,
                    startOffsetMillis = defaultClip.startOffsetMillis,
                    playbackDurationMillis = defaultClip.playbackDurationMillis,
                    fileSizeBytes = fileSizeBytes,
                    createdAt = timestamp,
                    updatedAt = timestamp
                )

                currentCoroutineContext().ensureActive()
                val insertedId = try {
                    audioAssetDao.insert(entity)
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        cleanupInsertedRowByStorageKey(session.storageKey)
                    }
                    throw cancelled
                } catch (error: Exception) {
                    return@withContext AudioAssetResult.Failure(
                        if (isInsufficientStorageError(error)) {
                            AudioAssetError.InsufficientStorage
                        } else {
                            AudioAssetError.DatabaseFailure
                        }
                    )
                }

                committed = true
                AudioAssetResult.Success(entity.copy(id = insertedId).toModel())
            } finally {
                withContext(NonCancellable) {
                    if (committed) {
                        fileStore.finishImport(session)
                    } else {
                        fileStore.rollbackImport(session)
                    }
                }
            }
        }
    }

    suspend fun rename(id: Long, newName: String): AudioAssetResult<AudioAsset> {
        val validName = when (val result = validateAudioAssetName(newName)) {
            is AudioAssetResult.Success -> result.value
            is AudioAssetResult.Failure -> return result
        }
        return mutationMutex.withLock {
            withContext(ioDispatcher) {
                val current = audioAssetDao.find(id)
                    ?: return@withContext AudioAssetResult.Failure(AudioAssetError.AssetNotFound)
                val updated = current.copy(name = validName, updatedAt = nowMillis())
                updateEntity(updated)
            }
        }
    }

    suspend fun updateClip(
        id: Long,
        startOffsetMillis: Long,
        playbackDurationMillis: Long
    ): AudioAssetResult<AudioAsset> = mutationMutex.withLock {
        withContext(ioDispatcher) {
            val current = audioAssetDao.find(id)
                ?: return@withContext AudioAssetResult.Failure(AudioAssetError.AssetNotFound)
            val clip = when (
                val result = validateAudioClip(
                    originalDurationMillis = current.originalDurationMillis,
                    startOffsetMillis = startOffsetMillis,
                    playbackDurationMillis = playbackDurationMillis
                )
            ) {
                is AudioAssetResult.Success -> result.value
                is AudioAssetResult.Failure -> return@withContext result
            }
            val updated = current.copy(
                startOffsetMillis = clip.startOffsetMillis,
                playbackDurationMillis = clip.playbackDurationMillis,
                updatedAt = nowMillis()
            )
            updateEntity(updated)
        }
    }

    suspend fun update(
        id: Long,
        name: String,
        startOffsetMillis: Long,
        playbackDurationMillis: Long
    ): AudioAssetResult<AudioAsset> {
        val validName = when (val result = validateAudioAssetName(name)) {
            is AudioAssetResult.Success -> result.value
            is AudioAssetResult.Failure -> return result
        }
        return mutationMutex.withLock {
            withContext(ioDispatcher) {
                val current = audioAssetDao.find(id)
                    ?: return@withContext AudioAssetResult.Failure(AudioAssetError.AssetNotFound)
                val clip = when (
                    val result = validateAudioClip(
                        originalDurationMillis = current.originalDurationMillis,
                        startOffsetMillis = startOffsetMillis,
                        playbackDurationMillis = playbackDurationMillis
                    )
                ) {
                    is AudioAssetResult.Success -> result.value
                    is AudioAssetResult.Failure -> return@withContext result
                }
                val updated = current.copy(
                    name = validName,
                    startOffsetMillis = clip.startOffsetMillis,
                    playbackDurationMillis = clip.playbackDurationMillis,
                    updatedAt = nowMillis()
                )
                updateEntity(updated)
            }
        }
    }

    suspend fun referencingBells(assetId: Long): List<BellItem> = withContext(ioDispatcher) {
        bellDao.findByAudioAssetId(assetId).map { it.toItem() }
    }

    suspend fun referencingBellCount(assetId: Long): Int = withContext(ioDispatcher) {
        bellDao.countByAudioAssetId(assetId)
    }

    private data class PendingAssetDeletion(
        val entity: AudioAssetEntity,
        val referencingBellIds: List<Long>,
        val clearedBellCount: Int
    )

    suspend fun delete(assetId: Long): AudioAssetResult<AudioAssetDeletion> = mutationMutex.withLock {
        withContext(ioDispatcher) {
            currentCoroutineContext().ensureActive()
            withBellLock {
                currentCoroutineContext().ensureActive()
                val existing = try {
                    audioAssetDao.find(assetId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    return@withBellLock AudioAssetResult.Failure(mapDatabaseError(error))
                } ?: return@withBellLock AudioAssetResult.Failure(AudioAssetError.AssetNotFound)

                currentCoroutineContext().ensureActive()
                fileStore.acquireActiveFile(existing.storageKey)
                try {
                    currentCoroutineContext().ensureActive()
                    var capturedPending: PendingAssetDeletion? = null
                    val pending = try {
                        transactionRunner.runInTransaction {
                            val current = audioAssetDao.find(assetId)
                                ?: return@runInTransaction null
                            val referencingIds = bellDao.findByAudioAssetId(assetId).map { it.id }
                            val clearedCount = bellDao.clearAudioAssetReference(assetId)
                            val deletedRows = audioAssetDao.deleteById(assetId)
                            if (deletedRows <= 0) {
                                return@runInTransaction null
                            }
                            PendingAssetDeletion(
                                entity = current,
                                referencingBellIds = referencingIds,
                                clearedBellCount = clearedCount
                            ).also { capturedPending = it }
                        }
                    } catch (cancelled: CancellationException) {
                        val committedSnapshot = capturedPending
                        if (committedSnapshot != null) {
                            withContext(NonCancellable) {
                                if (audioAssetDao.find(assetId) == null) {
                                    restoreDeletedAsset(committedSnapshot)
                                }
                            }
                        }
                        throw cancelled
                    } catch (error: Exception) {
                        return@withBellLock AudioAssetResult.Failure(mapDatabaseError(error))
                    } ?: return@withBellLock AudioAssetResult.Failure(AudioAssetError.AssetNotFound)

                    if (!currentCoroutineContext().isActive) {
                        withContext(NonCancellable) {
                            restoreDeletedAsset(pending)
                        }
                        currentCoroutineContext().ensureActive()
                    }

                    when (fileStore.deleteFile(pending.entity.storageKey)) {
                        AudioFileDeleteResult.Deleted,
                        AudioFileDeleteResult.AlreadyMissing -> {
                            AudioAssetResult.Success(
                                AudioAssetDeletion(
                                    asset = pending.entity.toModel(),
                                    clearedBellCount = pending.clearedBellCount
                                )
                            )
                        }
                        AudioFileDeleteResult.Failed -> {
                            withContext(NonCancellable) {
                                restoreDeletedAsset(pending)
                            }
                            AudioAssetResult.Failure(AudioAssetError.IoFailure)
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        fileStore.releaseActiveFile(existing.storageKey)
                    }
                }
            }
        }
    }

    private suspend fun restoreDeletedAsset(pending: PendingAssetDeletion) {
        try {
            transactionRunner.runInTransaction {
                if (audioAssetDao.find(pending.entity.id) == null) {
                    audioAssetDao.insert(pending.entity)
                }
                for (bellId in pending.referencingBellIds) {
                    val bell = bellDao.find(bellId) ?: continue
                    if (bell.audioAssetId == null) {
                        bellDao.update(bell.copy(audioAssetId = pending.entity.id))
                    }
                }
            }
        } catch (_: Exception) {
            // Best-effort compensation; caller still receives failure or cancellation.
        }
    }

    suspend fun resolveReadableFile(storageKey: String): AudioFileAvailability =
        withContext(ioDispatcher) {
            fileStore.resolveReadableFile(storageKey)
        }

    suspend fun resolveReadableFile(asset: AudioAsset): AudioFileAvailability =
        resolveReadableFile(asset.storageKey)

    suspend fun resolveReadableFileById(assetId: Long): AudioFileAvailability =
        withContext(ioDispatcher) {
            val asset = audioAssetDao.find(assetId) ?: return@withContext AudioFileAvailability.Missing
            fileStore.resolveReadableFile(asset.storageKey)
        }

    internal data class PlaybackClip(
        val file: File,
        val startOffsetMillis: Long,
        val durationMillis: Long
    )

    suspend fun playbackClip(assetId: Long): PlaybackClip? = mutationMutex.withLock {
        withContext(ioDispatcher) {
            val asset = audioAssetDao.find(assetId) ?: return@withContext null
            val availability = fileStore.resolveReadableFile(asset.storageKey)
            if (availability !is AudioFileAvailability.Readable) {
                onPlaybackFileUnavailable(asset.id, availability)
                return@withContext null
            }
            PlaybackClip(availability.file, asset.startOffsetMillis, asset.playbackDurationMillis)
        }
    }

    /**
     * Cleans up leftover `.tmp` files and orphan audio files not present in the database.
     *
     * Snapshot order (`filesOnDisk` -> `activeNames` -> `knownStorageKeys`) guarantees that
     * active imports cannot race with cleanup regardless of interleaving:
     * any file created by an import is registered in `activeNames` before creation and remains
     * registered until after its DB row is committed (or its rollback has removed the file).
     */
    suspend fun cleanupOrphanFiles(): OrphanCleanupResult = cleanupMutex.withLock {
        withContext(ioDispatcher) {
            val filesOnDisk = fileStore.listStoredFiles()
            if (filesOnDisk.isEmpty()) {
                return@withContext OrphanCleanupResult(
                    deletedTempFiles = 0,
                    deletedOrphanFiles = 0,
                    skippedActiveFiles = 0
                )
            }
            val activeNames = fileStore.snapshotActiveFileNames()
            val knownStorageKeys = audioAssetDao.allStorageKeys().toHashSet()

            var deletedTempFiles = 0
            var deletedOrphanFiles = 0
            var skippedActiveFiles = 0

            for (file in filesOnDisk) {
                currentCoroutineContext().ensureActive()
                val name = file.name
                if (name in activeNames) {
                    skippedActiveFiles += 1
                    continue
                }
                if (name.endsWith(AUDIO_TEMP_FILE_SUFFIX, ignoreCase = true)) {
                    if (file.delete()) {
                        deletedTempFiles += 1
                    }
                } else if (name !in knownStorageKeys) {
                    if (file.delete()) {
                        deletedOrphanFiles += 1
                    }
                }
            }

            OrphanCleanupResult(
                deletedTempFiles = deletedTempFiles,
                deletedOrphanFiles = deletedOrphanFiles,
                skippedActiveFiles = skippedActiveFiles
            )
        }
    }

    private suspend fun updateEntity(updated: AudioAssetEntity): AudioAssetResult<AudioAsset> {
        return try {
            val count = audioAssetDao.update(updated)
            if (count <= 0) {
                AudioAssetResult.Failure(AudioAssetError.AssetNotFound)
            } else {
                AudioAssetResult.Success(updated.toModel())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AudioAssetResult.Failure(
                if (isInsufficientStorageError(error)) {
                    AudioAssetError.InsufficientStorage
                } else {
                    AudioAssetError.DatabaseFailure
                }
            )
        }
    }

    private suspend fun cleanupInsertedRowByStorageKey(storageKey: String) {
        try {
            val inserted = audioAssetDao.findByStorageKey(storageKey)
            if (inserted != null) {
                audioAssetDao.deleteById(inserted.id)
            }
        } catch (_: Exception) {
            // Best-effort cleanup during cancellation rollback.
        }
    }

    private suspend fun <T> withBellLock(block: suspend () -> T): T {
        val lock = bellMutationLock
        return if (lock != null) lock.withLock { block() } else block()
    }

    private fun mapSourceOpenError(error: Exception): AudioAssetError = when (error) {
        is FileNotFoundException,
        is SecurityException,
        is IllegalArgumentException -> AudioAssetError.SourceUnreadable
        else -> if (isInsufficientStorageError(error)) {
            AudioAssetError.InsufficientStorage
        } else {
            AudioAssetError.SourceUnreadable
        }
    }

    private fun mapStorageError(error: Throwable): AudioAssetError =
        if (isInsufficientStorageError(error)) {
            AudioAssetError.InsufficientStorage
        } else {
            AudioAssetError.IoFailure
        }

    private fun mapDatabaseError(error: Throwable): AudioAssetError =
        if (isInsufficientStorageError(error)) {
            AudioAssetError.InsufficientStorage
        } else {
            AudioAssetError.DatabaseFailure
        }
}
