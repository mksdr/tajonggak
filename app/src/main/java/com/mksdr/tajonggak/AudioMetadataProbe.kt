package com.mksdr.tajonggak

import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val MIME_AUDIO_RAW = "audio/raw"

internal sealed interface AudioProbeResult {
    data class Valid(
        val durationMillis: Long,
        val mimeType: String?
    ) : AudioProbeResult

    data object UnsupportedFormat : AudioProbeResult
    data object CorruptedAudio : AudioProbeResult
}

internal interface AudioMetadataProbe {
    suspend fun probe(file: File): AudioProbeResult
}

internal fun normalizeAudioMimeType(raw: String?): String? =
    raw?.trim()
        ?.lowercase(Locale.ROOT)
        ?.substringBefore(';')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun hasPlatformAudioDecoder(mimeType: String): Boolean {
    val normalized = normalizeAudioMimeType(mimeType) ?: return false
    if (normalized == MIME_AUDIO_RAW) return true
    return try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(normalized, ignoreCase = true) }
        }
    } catch (_: Throwable) {
        true
    }
}

internal fun classifyPlayerPrepareFailure(
    audioTrackMime: String?,
    containerMime: String?,
    hasDecoderForMime: (String) -> Boolean = ::hasPlatformAudioDecoder
): AudioProbeResult {
    val trackMime = normalizeAudioMimeType(audioTrackMime)
    if (trackMime != null) {
        return if (hasDecoderForMime(trackMime)) {
            AudioProbeResult.CorruptedAudio
        } else {
            AudioProbeResult.UnsupportedFormat
        }
    }
    val fallbackMime = normalizeAudioMimeType(containerMime)
    if (fallbackMime != null && fallbackMime.startsWith("audio/")) {
        return if (hasDecoderForMime(fallbackMime)) {
            AudioProbeResult.CorruptedAudio
        } else {
            AudioProbeResult.UnsupportedFormat
        }
    }
    return AudioProbeResult.UnsupportedFormat
}

internal class AndroidAudioMetadataProbe(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hasDecoderForMime: (String) -> Boolean = ::hasPlatformAudioDecoder
) : AudioMetadataProbe {

    override suspend fun probe(file: File): AudioProbeResult = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            return@withContext AudioProbeResult.CorruptedAudio
        }

        var retrieverHasAudio = false
        var retrieverHasVideo = false
        var retrieverDurationMillis: Long? = null
        var retrieverMimeType: String? = null

        val retriever = MediaMetadataRetriever()
        try {
            FileInputStream(file).use { input ->
                retriever.setDataSource(input.fd)
            }
            retrieverHasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                ?.equals("yes", ignoreCase = true) == true
            retrieverHasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                ?.equals("yes", ignoreCase = true) == true
            retrieverDurationMillis = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
            retrieverMimeType = normalizeAudioMimeType(
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            )
        } catch (_: Exception) {
            // Fall through to MediaExtractor and MediaPlayer checks.
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
                // Best-effort release.
            }
        }

        currentCoroutineContext().ensureActive()
        if (retrieverHasVideo) {
            return@withContext AudioProbeResult.UnsupportedFormat
        }

        var audioTrackMime: String? = null
        var hasVideoTrack = false
        var extractorDurationMillis: Long? = null

        val extractor = MediaExtractor()
        try {
            FileInputStream(file).use { input ->
                extractor.setDataSource(input.fd)
            }
            val trackCount = extractor.trackCount
            for (index in 0 until trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = normalizeAudioMimeType(format.getString(MediaFormat.KEY_MIME))
                when {
                    mime != null && mime.startsWith("audio/") -> {
                        if (audioTrackMime == null) {
                            audioTrackMime = mime
                            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                                if (durationUs > 0L) {
                                    extractorDurationMillis = ((durationUs + 500L) / 1_000L).coerceAtLeast(1L)
                                }
                            }
                        }
                    }
                    mime != null && mime.startsWith("video/") -> {
                        hasVideoTrack = true
                    }
                }
            }
        } catch (_: Exception) {
            // Handled using combined probe signals below.
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
                // Best-effort release.
            }
        }

        currentCoroutineContext().ensureActive()
        if (hasVideoTrack) {
            return@withContext AudioProbeResult.UnsupportedFormat
        }
        if (!retrieverHasAudio && audioTrackMime == null) {
            return@withContext AudioProbeResult.UnsupportedFormat
        }

        var playerDurationMillis: Long? = null
        val player = MediaPlayer()
        try {
            FileInputStream(file).use { input ->
                player.setDataSource(input.fd)
            }
            player.prepare()
            val preparedDuration = player.duration.toLong()
            if (preparedDuration > 0L) {
                playerDurationMillis = preparedDuration
            }
        } catch (_: Exception) {
            return@withContext classifyPlayerPrepareFailure(
                audioTrackMime = audioTrackMime,
                containerMime = retrieverMimeType,
                hasDecoderForMime = hasDecoderForMime
            )
        } finally {
            try {
                player.release()
            } catch (_: Exception) {
                // Best-effort release.
            }
        }

        val durationMillis = retrieverDurationMillis ?: playerDurationMillis ?: extractorDurationMillis
        if (durationMillis == null || durationMillis <= 0L) {
            return@withContext AudioProbeResult.CorruptedAudio
        }

        val mimeType = retrieverMimeType?.takeIf { it.startsWith("audio/") }
            ?: audioTrackMime
            ?: retrieverMimeType

        AudioProbeResult.Valid(
            durationMillis = durationMillis,
            mimeType = mimeType
        )
    }
}
