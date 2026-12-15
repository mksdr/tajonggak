package com.mksdr.tajonggak

import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal const val AUDIO_TEMP_FILE_SUFFIX = ".tmp"
private const val AUDIO_ASSET_KEY_PREFIX = "asset_"
private const val AUDIO_ASSET_KEY_SUFFIX = ".audio"
private const val COPY_BUFFER_SIZE_BYTES = 16 * 1024
private const val MAX_STORAGE_KEY_LENGTH = 128

private val STORAGE_KEY_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")

internal sealed interface AudioFileDeleteResult {
    data object Deleted : AudioFileDeleteResult
    data object AlreadyMissing : AudioFileDeleteResult
    data object Failed : AudioFileDeleteResult
}

internal fun isValidStorageKey(storageKey: String): Boolean {
    if (storageKey.isEmpty() || storageKey.length > MAX_STORAGE_KEY_LENGTH) return false
    if (storageKey.endsWith(AUDIO_TEMP_FILE_SUFFIX, ignoreCase = true)) return false
    if (storageKey.contains("..") || storageKey.contains('/') || storageKey.contains('\\')) return false
    return STORAGE_KEY_PATTERN.matches(storageKey)
}

internal fun isInsufficientStorageError(throwable: Throwable): Boolean {
    val visited = HashSet<Throwable>()
    var current: Throwable? = throwable
    while (current != null && visited.add(current)) {
        if (current.javaClass.name == "android.database.sqlite.SQLiteFullException") {
            return true
        }
        if (isEnospcErrnoException(current)) {
            return true
        }
        val message = current.message?.lowercase(Locale.ROOT)
        if (message != null && (
                "enospc" in message ||
                    "no space left on device" in message ||
                    "not enough space" in message ||
                    "disk full" in message ||
                    "database or disk is full" in message
                )
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

internal fun isUnsupportedSyncError(throwable: Throwable): Boolean {
    if (isInsufficientStorageError(throwable)) return false
    val visited = HashSet<Throwable>()
    var current: Throwable? = throwable
    while (current != null && visited.add(current)) {
        if (isUnsupportedSyncErrnoException(current)) {
            return true
        }
        val message = current.message?.lowercase(Locale.ROOT)
        if (message != null && (
                "einval" in message ||
                    "enotsup" in message ||
                    "eopnotsupp" in message ||
                    "enosys" in message ||
                    "operation not supported" in message ||
                    "function not implemented" in message ||
                    "invalid argument" in message
                )
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

private fun isEnospcErrnoException(throwable: Throwable): Boolean = try {
    if (throwable is ErrnoException) {
        val enospc = OsConstants.ENOSPC
        enospc > 0 && throwable.errno == enospc
    } else {
        false
    }
} catch (_: Throwable) {
    // Plain JVM unit tests use stubbed android.jar classes where OsConstants/ErrnoException may throw.
    false
}

private fun isUnsupportedSyncErrnoException(throwable: Throwable): Boolean = try {
    if (throwable is ErrnoException) {
        val errno = throwable.errno
        if (errno <= 0) {
            false
        } else {
            val unsupported = intArrayOf(
                OsConstants.EINVAL,
                OsConstants.ENOSYS,
                OsConstants.ENOTSUP,
                OsConstants.EOPNOTSUPP
            )
            unsupported.any { it > 0 && errno == it }
        }
    } else {
        false
    }
} catch (_: Throwable) {
    false
}

internal class AudioSourceReadException(cause: Throwable) : IOException("Failed to read audio source", cause)

internal class AudioStorageWriteException(cause: Throwable) : IOException("Failed to write audio file", cause)

internal class AudioImportSession internal constructor(
    val tempFile: File,
    val storageKey: String,
    val finalFile: File
) {
    @Volatile internal var promoted: Boolean = false
    @Volatile internal var finalReserved: Boolean = false
    @Volatile internal var closed: Boolean = false
}

internal suspend fun streamCopyWithCancellation(
    input: InputStream,
    output: OutputStream,
    bufferSize: Int = COPY_BUFFER_SIZE_BYTES
): Long {
    val buffer = ByteArray(bufferSize)
    var totalBytes = 0L
    val cancelCloseHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
        if (cause != null) {
            try {
                input.close()
            } catch (_: IOException) {
                // Best-effort close to unblock a blocked read upon cancellation.
            }
        }
    }
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = try {
                runInterruptible { input.read(buffer) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                throw AudioSourceReadException(error)
            } catch (error: SecurityException) {
                currentCoroutineContext().ensureActive()
                throw AudioSourceReadException(error)
            } catch (error: RuntimeException) {
                currentCoroutineContext().ensureActive()
                throw AudioSourceReadException(error)
            }
            if (read < 0) break
            if (read == 0) continue
            currentCoroutineContext().ensureActive()
            try {
                runInterruptible { output.write(buffer, 0, read) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                throw AudioStorageWriteException(error)
            }
            totalBytes += read.toLong()
        }
        return totalBytes
    } finally {
        cancelCloseHandle?.dispose()
    }
}

private fun defaultDeleteFile(file: File): AudioFileDeleteResult {
    if (!file.exists()) return AudioFileDeleteResult.AlreadyMissing
    return try {
        if (Files.deleteIfExists(file.toPath())) {
            AudioFileDeleteResult.Deleted
        } else {
            AudioFileDeleteResult.AlreadyMissing
        }
    } catch (_: IOException) {
        if (!file.exists()) AudioFileDeleteResult.AlreadyMissing else AudioFileDeleteResult.Failed
    } catch (_: SecurityException) {
        if (!file.exists()) AudioFileDeleteResult.AlreadyMissing else AudioFileDeleteResult.Failed
    }
}

internal class AudioFileStore(
    private val baseDir: File,
    private val keyGenerator: () -> String = {
        "$AUDIO_ASSET_KEY_PREFIX${UUID.randomUUID().toString().replace("-", "")}$AUDIO_ASSET_KEY_SUFFIX"
    },
    private val tempNameGenerator: () -> String = {
        "import_${UUID.randomUUID().toString().replace("-", "")}$AUDIO_TEMP_FILE_SUFFIX"
    },
    private val streamCopier: suspend (InputStream, OutputStream) -> Long = { input, output ->
        streamCopyWithCancellation(input, output)
    },
    private val syncOutput: (FileOutputStream) -> Unit = { it.fd.sync() },
    private val deleteTargetFile: (File) -> AudioFileDeleteResult = ::defaultDeleteFile
) {
    private val activeLock = Any()
    private val activeFileCounts = HashMap<String, Int>()

    private fun registerActive(fileName: String) {
        synchronized(activeLock) {
            activeFileCounts[fileName] = (activeFileCounts[fileName] ?: 0) + 1
        }
    }

    private fun unregisterActive(fileName: String) {
        synchronized(activeLock) {
            val count = activeFileCounts[fileName] ?: return
            if (count <= 1) {
                activeFileCounts.remove(fileName)
            } else {
                activeFileCounts[fileName] = count - 1
            }
        }
    }

    fun acquireActiveFile(fileName: String) {
        registerActive(fileName)
    }

    fun releaseActiveFile(fileName: String) {
        unregisterActive(fileName)
    }

    fun snapshotActiveFileNames(): Set<String> = synchronized(activeLock) {
        activeFileCounts.keys.toSet()
    }

    fun beginImport(): AudioImportSession {
        ensureBaseDirectory()
        val tempName = tempNameGenerator()
        require(
            tempName.endsWith(AUDIO_TEMP_FILE_SUFFIX) &&
                !tempName.contains('/') &&
                !tempName.contains('\\') &&
                !tempName.contains("..")
        ) {
            "Invalid temporary file name: $tempName"
        }
        val storageKey = keyGenerator()
        require(isValidStorageKey(storageKey)) {
            "Generated invalid storageKey: $storageKey"
        }
        val tempFile = resolveSafeChild(tempName)
            ?: throw AudioStorageWriteException(IOException("Unsafe temp path: $tempName"))
        val finalFile = resolveSafeChild(storageKey)
            ?: throw AudioStorageWriteException(IOException("Unsafe storageKey path: $storageKey"))

        registerActive(tempFile.name)
        return AudioImportSession(
            tempFile = tempFile,
            storageKey = storageKey,
            finalFile = finalFile
        )
    }

    suspend fun copyToTempFile(session: AudioImportSession, input: InputStream): Long {
        ensureBaseDirectory()
        val output = try {
            FileOutputStream(session.tempFile)
        } catch (error: IOException) {
            throw AudioStorageWriteException(error)
        }
        return output.use { out ->
            val copied = streamCopier(input, out)
            try {
                out.flush()
                try {
                    syncOutput(out)
                } catch (error: IOException) {
                    if (!isUnsupportedSyncError(error)) {
                        throw error
                    }
                }
            } catch (error: IOException) {
                throw AudioStorageWriteException(error)
            }
            copied
        }
    }

    fun promoteToFinal(session: AudioImportSession) {
        ensureBaseDirectory()
        if (!session.finalReserved) {
            registerActive(session.storageKey)
            session.finalReserved = true
        }
        if (session.finalFile.exists()) {
            throw AudioStorageWriteException(
                IOException("Target audio file already exists: ${session.storageKey}")
            )
        }
        try {
            try {
                Files.move(
                    session.tempFile.toPath(),
                    session.finalFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(session.tempFile.toPath(), session.finalFile.toPath())
            }
        } catch (error: IOException) {
            if (!session.tempFile.renameTo(session.finalFile)) {
                throw AudioStorageWriteException(error)
            }
        }
        session.promoted = true
    }

    fun finishImport(session: AudioImportSession) {
        if (session.closed) return
        session.closed = true
        try {
            if (session.tempFile.exists()) {
                session.tempFile.delete()
            }
        } finally {
            unregisterActive(session.tempFile.name)
            if (session.finalReserved) {
                unregisterActive(session.storageKey)
            }
        }
    }

    fun rollbackImport(session: AudioImportSession) {
        if (session.closed) return
        session.closed = true
        try {
            if (session.tempFile.exists()) {
                session.tempFile.delete()
            }
            if (session.promoted && session.finalFile.exists()) {
                session.finalFile.delete()
            }
        } finally {
            unregisterActive(session.tempFile.name)
            if (session.finalReserved) {
                unregisterActive(session.storageKey)
            }
        }
    }

    fun resolveReadableFile(storageKey: String): AudioFileAvailability {
        if (!isValidStorageKey(storageKey)) {
            return AudioFileAvailability.InvalidStorageKey
        }
        val file = resolveSafeChild(storageKey) ?: return AudioFileAvailability.InvalidStorageKey
        if (!file.exists()) {
            return AudioFileAvailability.Missing
        }
        if (!file.isFile || !file.canRead()) {
            return AudioFileAvailability.UnreadableOrCorrupted
        }
        val size = file.length()
        if (size <= 0L) {
            return AudioFileAvailability.UnreadableOrCorrupted
        }
        return AudioFileAvailability.Readable(file = file, fileSizeBytes = size)
    }

    fun deleteFile(storageKey: String): AudioFileDeleteResult {
        if (!isValidStorageKey(storageKey)) return AudioFileDeleteResult.Failed
        val file = resolveSafeChild(storageKey) ?: return AudioFileDeleteResult.Failed
        return deleteTargetFile(file)
    }

    fun listStoredFiles(): List<File> {
        if (!baseDir.exists() || !baseDir.isDirectory) return emptyList()
        return baseDir.listFiles()?.filter { it.isFile }.orEmpty()
    }

    private fun ensureBaseDirectory() {
        if (!baseDir.exists() && !baseDir.mkdirs() && !baseDir.isDirectory) {
            throw AudioStorageWriteException(
                IOException("Could not create audio asset directory: ${baseDir.absolutePath}")
            )
        }
        if (!baseDir.isDirectory) {
            throw AudioStorageWriteException(
                IOException("Audio asset path is not a directory: ${baseDir.absolutePath}")
            )
        }
    }

    private fun resolveSafeChild(fileName: String): File? {
        if (fileName.isEmpty() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        return try {
            val canonicalBase = baseDir.canonicalFile
            val candidate = File(baseDir, fileName)
            if (candidate.canonicalFile.parentFile == canonicalBase) candidate else null
        } catch (_: IOException) {
            null
        }
    }
}
