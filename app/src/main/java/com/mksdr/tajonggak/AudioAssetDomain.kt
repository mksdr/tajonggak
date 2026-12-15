package com.mksdr.tajonggak

import java.io.File

const val DEFAULT_PLAYBACK_DURATION_MILLIS = 5_000L
const val MAX_PLAYBACK_DURATION_MILLIS = 300_000L
const val TIME_EDIT_STEP_MILLIS = 100L

const val MIN_BELL_VOLUME = 0
const val MAX_BELL_VOLUME = 100
const val DEFAULT_BELL_VOLUME = 100

internal const val AUDIO_ASSETS_DIRECTORY = "audio_assets"

data class AudioAsset(
    val id: Long,
    val name: String,
    val storageKey: String,
    val mimeType: String?,
    val originalDurationMillis: Long,
    val startOffsetMillis: Long,
    val playbackDurationMillis: Long,
    val fileSizeBytes: Long,
    val createdAt: Long,
    val updatedAt: Long
) {
    val endOffsetMillis: Long
        get() = startOffsetMillis + playbackDurationMillis
}

data class AudioClip(
    val startOffsetMillis: Long,
    val playbackDurationMillis: Long
) {
    val endOffsetMillis: Long
        get() = startOffsetMillis + playbackDurationMillis
}

data class AudioAssetDeletion(
    val asset: AudioAsset,
    val clearedBellCount: Int
)

data class OrphanCleanupResult(
    val deletedTempFiles: Int,
    val deletedOrphanFiles: Int,
    val skippedActiveFiles: Int
) {
    val totalDeletedFiles: Int
        get() = deletedTempFiles + deletedOrphanFiles
}

sealed interface AudioFileAvailability {
    data class Readable(
        val file: File,
        val fileSizeBytes: Long
    ) : AudioFileAvailability

    data object Missing : AudioFileAvailability
    data object InvalidStorageKey : AudioFileAvailability
    data object UnreadableOrCorrupted : AudioFileAvailability
}

sealed interface AudioAssetError {
    data object BlankName : AudioAssetError
    data object InvalidOriginalDuration : AudioAssetError
    data object NegativeStartOffset : AudioAssetError
    data object StartOffsetOutOfRange : AudioAssetError
    data object NonPositivePlaybackDuration : AudioAssetError
    data class PlaybackDurationExceedsLimit(
        val maxDurationMillis: Long = MAX_PLAYBACK_DURATION_MILLIS
    ) : AudioAssetError
    data object ClipExceedsOriginalDuration : AudioAssetError
    data class InvalidVolume(
        val volume: Int,
        val minVolume: Int = MIN_BELL_VOLUME,
        val maxVolume: Int = MAX_BELL_VOLUME
    ) : AudioAssetError
    data object InvalidTimeFormat : AudioAssetError
    data object UnsupportedTimeStep : AudioAssetError
    data object SourceUnreadable : AudioAssetError
    data object UnsupportedFormat : AudioAssetError
    data object CorruptedAudio : AudioAssetError
    data object InsufficientStorage : AudioAssetError
    data object IoFailure : AudioAssetError
    data object DatabaseFailure : AudioAssetError
    data object AssetNotFound : AudioAssetError
    data object MissingFile : AudioAssetError
}

sealed interface AudioAssetResult<out T> {
    data class Success<T>(val value: T) : AudioAssetResult<T>
    data class Failure(val error: AudioAssetError) : AudioAssetResult<Nothing>
}

fun validateAudioAssetName(rawName: String): AudioAssetResult<String> {
    val trimmed = rawName.trim()
    return if (trimmed.isEmpty()) {
        AudioAssetResult.Failure(AudioAssetError.BlankName)
    } else {
        AudioAssetResult.Success(trimmed)
    }
}

fun calculateDefaultAudioClip(originalDurationMillis: Long): AudioAssetResult<AudioClip> {
    if (originalDurationMillis <= 0L) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration)
    }
    return AudioAssetResult.Success(
        AudioClip(
            startOffsetMillis = 0L,
            playbackDurationMillis = minOf(DEFAULT_PLAYBACK_DURATION_MILLIS, originalDurationMillis)
        )
    )
}

fun validateAudioClip(
    originalDurationMillis: Long,
    startOffsetMillis: Long,
    playbackDurationMillis: Long
): AudioAssetResult<AudioClip> {
    if (originalDurationMillis <= 0L) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration)
    }
    if (startOffsetMillis < 0L) {
        return AudioAssetResult.Failure(AudioAssetError.NegativeStartOffset)
    }
    if (startOffsetMillis >= originalDurationMillis) {
        return AudioAssetResult.Failure(AudioAssetError.StartOffsetOutOfRange)
    }
    if (playbackDurationMillis <= 0L) {
        return AudioAssetResult.Failure(AudioAssetError.NonPositivePlaybackDuration)
    }
    if (playbackDurationMillis > MAX_PLAYBACK_DURATION_MILLIS) {
        return AudioAssetResult.Failure(AudioAssetError.PlaybackDurationExceedsLimit())
    }
    val remainingDurationMillis = originalDurationMillis - startOffsetMillis
    if (playbackDurationMillis > remainingDurationMillis) {
        return AudioAssetResult.Failure(AudioAssetError.ClipExceedsOriginalDuration)
    }
    if (
        startOffsetMillis % TIME_EDIT_STEP_MILLIS != 0L ||
        (playbackDurationMillis % TIME_EDIT_STEP_MILLIS != 0L &&
            playbackDurationMillis != remainingDurationMillis)
    ) {
        return AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep)
    }
    return AudioAssetResult.Success(
        AudioClip(
            startOffsetMillis = startOffsetMillis,
            playbackDurationMillis = playbackDurationMillis
        )
    )
}

fun isValidBellVolume(volume: Int): Boolean =
    volume in MIN_BELL_VOLUME..MAX_BELL_VOLUME

fun validateBellVolume(volume: Int): AudioAssetResult<Int> =
    if (isValidBellVolume(volume)) {
        AudioAssetResult.Success(volume)
    } else {
        AudioAssetResult.Failure(AudioAssetError.InvalidVolume(volume))
    }

internal fun requireValidBellVolume(volume: Int): Int {
    require(isValidBellVolume(volume)) {
        "Bell volume must be in $MIN_BELL_VOLUME..$MAX_BELL_VOLUME, but was $volume"
    }
    return volume
}

fun snapToTimeEditStep(millis: Long): Long {
    if (millis <= 0L) return 0L
    val quotient = millis / TIME_EDIT_STEP_MILLIS
    val remainder = millis % TIME_EDIT_STEP_MILLIS
    val halfStep = TIME_EDIT_STEP_MILLIS / 2L
    return if (remainder >= halfStep && quotient < Long.MAX_VALUE / TIME_EDIT_STEP_MILLIS) {
        (quotient + 1L) * TIME_EDIT_STEP_MILLIS
    } else {
        quotient * TIME_EDIT_STEP_MILLIS
    }
}

fun maxStartOffsetMillis(originalDurationMillis: Long): Long {
    if (originalDurationMillis <= 0L) return 0L
    return ((originalDurationMillis - 1L) / TIME_EDIT_STEP_MILLIS) * TIME_EDIT_STEP_MILLIS
}

fun maxPlaybackDurationMillis(
    originalDurationMillis: Long,
    startOffsetMillis: Long
): Long {
    if (originalDurationMillis <= 0L || startOffsetMillis < 0L || startOffsetMillis >= originalDurationMillis) {
        return 0L
    }
    return minOf(MAX_PLAYBACK_DURATION_MILLIS, originalDurationMillis - startOffsetMillis)
}

fun normalizeAudioClip(
    originalDurationMillis: Long,
    startOffsetMillis: Long,
    playbackDurationMillis: Long
): AudioAssetResult<AudioClip> {
    if (originalDurationMillis <= 0L) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration)
    }
    val maxStart = maxStartOffsetMillis(originalDurationMillis)
    val clampedStart = startOffsetMillis.coerceIn(0L, maxStart)
    val normalizedStart = snapToTimeEditStep(clampedStart).coerceIn(0L, maxStart)

    val maxDuration = minOf(MAX_PLAYBACK_DURATION_MILLIS, originalDurationMillis - normalizedStart)
    val normalizedDuration = when {
        playbackDurationMillis >= maxDuration -> maxDuration
        maxDuration < TIME_EDIT_STEP_MILLIS -> maxDuration
        playbackDurationMillis <= TIME_EDIT_STEP_MILLIS -> TIME_EDIT_STEP_MILLIS
        else -> snapToTimeEditStep(playbackDurationMillis).coerceIn(TIME_EDIT_STEP_MILLIS, maxDuration)
    }
    return AudioAssetResult.Success(
        AudioClip(
            startOffsetMillis = normalizedStart,
            playbackDurationMillis = normalizedDuration
        )
    )
}

fun stepStartOffsetMillis(
    originalDurationMillis: Long,
    currentStartOffsetMillis: Long,
    deltaSteps: Int
): Long {
    if (originalDurationMillis <= 0L) return 0L
    val maxStart = maxStartOffsetMillis(originalDurationMillis)
    val base = snapToTimeEditStep(currentStartOffsetMillis.coerceIn(0L, maxStart)).coerceIn(0L, maxStart)
    val deltaMillis = deltaSteps.toLong() * TIME_EDIT_STEP_MILLIS
    val candidate = try {
        Math.addExact(base, deltaMillis)
    } catch (_: ArithmeticException) {
        if (deltaMillis > 0L) maxStart else 0L
    }
    return candidate.coerceIn(0L, maxStart)
}

fun stepPlaybackDurationMillis(
    originalDurationMillis: Long,
    startOffsetMillis: Long,
    currentPlaybackDurationMillis: Long,
    deltaSteps: Int
): Long {
    val maxDuration = maxPlaybackDurationMillis(originalDurationMillis, startOffsetMillis)
    if (maxDuration <= 0L) return 0L
    if (maxDuration < TIME_EDIT_STEP_MILLIS) return maxDuration
    if (deltaSteps == 0) {
        return when {
            currentPlaybackDurationMillis >= maxDuration -> maxDuration
            currentPlaybackDurationMillis <= TIME_EDIT_STEP_MILLIS -> TIME_EDIT_STEP_MILLIS
            else -> snapToTimeEditStep(currentPlaybackDurationMillis).coerceIn(TIME_EDIT_STEP_MILLIS, maxDuration)
        }
    }
    if (deltaSteps < 0 &&
        currentPlaybackDurationMillis >= maxDuration &&
        maxDuration % TIME_EDIT_STEP_MILLIS != 0L
    ) {
        val floorBelow = (maxDuration / TIME_EDIT_STEP_MILLIS) * TIME_EDIT_STEP_MILLIS
        val remainingSteps = deltaSteps + 1
        val target = floorBelow + remainingSteps.toLong() * TIME_EDIT_STEP_MILLIS
        return target.coerceIn(TIME_EDIT_STEP_MILLIS, maxDuration)
    }
    val base = if (currentPlaybackDurationMillis >= maxDuration) {
        maxDuration
    } else {
        snapToTimeEditStep(currentPlaybackDurationMillis.coerceIn(TIME_EDIT_STEP_MILLIS, maxDuration))
            .coerceIn(TIME_EDIT_STEP_MILLIS, maxDuration)
    }
    val deltaMillis = deltaSteps.toLong() * TIME_EDIT_STEP_MILLIS
    val candidate = try {
        Math.addExact(base, deltaMillis)
    } catch (_: ArithmeticException) {
        if (deltaMillis > 0L) maxDuration else TIME_EDIT_STEP_MILLIS
    }
    return candidate.coerceIn(TIME_EDIT_STEP_MILLIS, maxDuration)
}

/**
 * Parses a time string in 0.1-second (`100ms`) units into milliseconds.
 *
 * Accepts either decimal seconds (e.g. `"5"`, `"5.0"`, `"12.3"`, `"300.0"`)
 * or `mm:ss(.t)` format (e.g. `"01:30.5"`, `"5:00"`).
 */
fun parseTimeTenthsToMillis(input: String): AudioAssetResult<Long> {
    val trimmed = input.trim()
    if (trimmed.isEmpty() || trimmed.startsWith('-') || trimmed.startsWith('+')) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    return if (':' in trimmed) {
        parseMinutesSecondsTenths(trimmed)
    } else {
        parseDecimalSecondsTenths(trimmed)
    }
}

private fun parseDecimalSecondsTenths(text: String): AudioAssetResult<Long> {
    val parts = text.split('.')
    if (parts.size > 2) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    val wholePart = parts[0]
    if (!isAsciiDigits(wholePart)) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    val tenths = if (parts.size == 2) {
        val fracPart = parts[1]
        if (!isAsciiDigits(fracPart)) {
            return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
        }
        if (fracPart.length > 1) {
            return AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep)
        }
        (fracPart[0] - '0').toLong()
    } else {
        0L
    }
    return try {
        val seconds = wholePart.toLong()
        val millis = Math.addExact(Math.multiplyExact(seconds, 1_000L), tenths * TIME_EDIT_STEP_MILLIS)
        AudioAssetResult.Success(millis)
    } catch (_: NumberFormatException) {
        AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    } catch (_: ArithmeticException) {
        AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
}

private fun parseMinutesSecondsTenths(text: String): AudioAssetResult<Long> {
    val colonParts = text.split(':')
    if (colonParts.size != 2) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    val minutesPart = colonParts[0]
    val secondsText = colonParts[1]
    if (!isAsciiDigits(minutesPart)) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    val dotParts = secondsText.split('.')
    if (dotParts.size > 2) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    val wholeSecondsPart = dotParts[0]
    if (wholeSecondsPart.length !in 1..2 || !isAsciiDigits(wholeSecondsPart)) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    val tenths = if (dotParts.size == 2) {
        val fracPart = dotParts[1]
        if (!isAsciiDigits(fracPart)) {
            return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
        }
        if (fracPart.length > 1) {
            return AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep)
        }
        (fracPart[0] - '0').toLong()
    } else {
        0L
    }
    val wholeSeconds = wholeSecondsPart.toLong()
    if (wholeSeconds !in 0L..59L) {
        return AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
    return try {
        val minutes = minutesPart.toLong()
        val totalSeconds = Math.addExact(Math.multiplyExact(minutes, 60L), wholeSeconds)
        val millis = Math.addExact(Math.multiplyExact(totalSeconds, 1_000L), tenths * TIME_EDIT_STEP_MILLIS)
        AudioAssetResult.Success(millis)
    } catch (_: NumberFormatException) {
        AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    } catch (_: ArithmeticException) {
        AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat)
    }
}

private fun isAsciiDigits(value: String): Boolean =
    value.isNotEmpty() && value.all { it in '0'..'9' }

/**
 * Formats non-negative milliseconds into locale-independent tenths-of-a-second format (e.g. `"5.0"`, `"12.3"`).
 */
fun formatSecondsTenths(millis: Long): String {
    require(millis >= 0L) { "millis must be non-negative: $millis" }
    val snapped = snapToTimeEditStep(millis)
    val seconds = snapped / 1_000L
    val tenths = (snapped % 1_000L) / TIME_EDIT_STEP_MILLIS
    return "$seconds.$tenths"
}

/**
 * Formats non-negative milliseconds into locale-independent `mm:ss.t` format (e.g. `"00:05.0"`, `"05:00.0"`).
 */
fun formatMinutesSecondsTenths(millis: Long): String {
    require(millis >= 0L) { "millis must be non-negative: $millis" }
    val snapped = snapToTimeEditStep(millis)
    val totalSeconds = snapped / 1_000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    val tenths = (snapped % 1_000L) / TIME_EDIT_STEP_MILLIS
    val minuteStr = if (minutes < 10L) "0$minutes" else minutes.toString()
    val secondStr = if (seconds < 10L) "0$seconds" else seconds.toString()
    return "$minuteStr:$secondStr.$tenths"
}
