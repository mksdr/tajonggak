package com.mksdr.tajonggak

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val SYSTEM_DEFAULT_AUDIO_LABEL = "시스템 기본 알람음"

internal val SYSTEM_DEFAULT_DURATION_LABEL: String =
    if (DEFAULT_PLAYBACK_DURATION_MILLIS % 1_000L == 0L && DEFAULT_PLAYBACK_DURATION_MILLIS < 60_000L) {
        "${DEFAULT_PLAYBACK_DURATION_MILLIS / 1_000L}초"
    } else {
        formatAudioDurationKorean(DEFAULT_PLAYBACK_DURATION_MILLIS)
    }

internal val SYSTEM_DEFAULT_AUDIO_SUMMARY: String =
    "$SYSTEM_DEFAULT_AUDIO_LABEL · $SYSTEM_DEFAULT_DURATION_LABEL"

internal enum class AppDestination {
    BELL_LIST,
    AUDIO_LIBRARY,
    AUDIO_PICKER,
    BELL_FOLDERS
}

internal enum class AudioLibraryMode {
    MANAGE,
    PICKER
}

internal sealed interface PreviewTarget {
    data class Asset(val assetId: Long) : PreviewTarget
    data object Editor : PreviewTarget
}

internal data class AudioPreviewUiState(
    val state: AudioPreviewState = AudioPreviewState.IDLE,
    val target: PreviewTarget? = null,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = state == AudioPreviewState.PREPARING || state == AudioPreviewState.PLAYING

    fun isActiveForAsset(assetId: Long): Boolean =
        isActive && target == PreviewTarget.Asset(assetId)

    val isActiveForEditor: Boolean
        get() = isActive && target == PreviewTarget.Editor

    val displayErrorMessage: String?
        get() = when {
            errorMessage != null -> errorMessage
            state == AudioPreviewState.FAILED ->
                "음원을 미리 듣지 못했습니다. 오디오 파일이 손상되었거나 현재 기기에서 재생할 수 없습니다."
            state == AudioPreviewState.BLOCKED_BY_SCHEDULED_PLAYBACK ->
                "예약된 종소리가 재생 중이라 미리 듣기를 시작할 수 없습니다. 종소리가 끝난 뒤 다시 시도해 주세요."
            else -> null
        }
}

internal data class AudioEditorSession(
    val sessionId: Long,
    val assetId: Long? = null,
    val stagedImport: StagedAudioImport? = null,
    val initialName: String,
    val originalDurationMillis: Long,
    val initialStartOffsetMillis: Long,
    val initialPlaybackDurationMillis: Long,
    val assignToBellOnSave: Boolean = false,
    val unavailableFileState: AudioFileAvailability? = null
) {
    val isNewImport: Boolean
        get() = assetId == null

    val isFileUnavailable: Boolean
        get() = unavailableFileState != null && unavailableFileState !is AudioFileAvailability.Readable
}

internal data class PendingBellAudioSelection(
    val eventId: Long,
    val assetId: Long
)

internal data class DeletedAudioAssetEvent(
    val eventId: Long,
    val assetId: Long
)

internal data class AudioUiState(
    val isImporting: Boolean = false,
    val isSaving: Boolean = false,
    val editorSession: AudioEditorSession? = null,
    val errorMessage: String? = null,
    val pendingBellAudioSelection: PendingBellAudioSelection? = null,
    val deletedAudioAssetEvent: DeletedAudioAssetEvent? = null
)

internal fun AudioAssetError.toKoreanMessage(): String = when (this) {
    AudioAssetError.BlankName -> "음원 이름을 입력해 주세요."
    AudioAssetError.InvalidOriginalDuration -> "오디오 길이를 확인할 수 없습니다."
    AudioAssetError.NegativeStartOffset -> "시작 위치는 0.0초 이상이어야 합니다."
    AudioAssetError.StartOffsetOutOfRange -> "시작 위치는 원본 전체 길이보다 작아야 합니다."
    AudioAssetError.NonPositivePlaybackDuration -> "재생 지속 시간은 0초보다 커야 합니다."
    is AudioAssetError.PlaybackDurationExceedsLimit ->
        "재생 지속 시간은 최대 5분(300.0초)까지 설정할 수 있습니다."
    AudioAssetError.ClipExceedsOriginalDuration ->
        "시작 위치와 재생 지속 시간의 합이 원본 전체 길이를 초과할 수 없습니다."
    is AudioAssetError.InvalidVolume ->
        "음량은 ${minVolume}%~${maxVolume}% 범위로 설정해 주세요."
    AudioAssetError.InvalidTimeFormat ->
        "올바른 시간 형식으로 입력해 주세요 (예: 5.0 또는 01:30.5)."
    AudioAssetError.UnsupportedTimeStep ->
        "0.1초 단위로 입력해 주세요."
    AudioAssetError.SourceUnreadable ->
        "선택한 오디오 파일을 읽을 수 없습니다. 파일 접근 상태를 확인해 주세요."
    AudioAssetError.UnsupportedFormat ->
        "지원하지 않는 파일 형식입니다. 기기에서 재생 가능한 오디오 파일을 선택해 주세요."
    AudioAssetError.CorruptedAudio ->
        "오디오 파일이 손상되었거나 재생 정보를 확인할 수 없습니다."
    AudioAssetError.InsufficientStorage ->
        "기기 저장 공간이 부족해 음원을 저장할 수 없습니다."
    AudioAssetError.IoFailure ->
        "음원 파일을 처리하는 중 입출력 오류가 발생했습니다."
    AudioAssetError.DatabaseFailure ->
        "음원 정보를 저장하는 중 오류가 발생했습니다."
    AudioAssetError.AssetNotFound ->
        "음원 정보를 찾을 수 없습니다."
    AudioAssetError.MissingFile ->
        "저장된 오디오 파일을 찾을 수 없습니다."
}

internal fun suggestAudioNameFromDisplayName(rawDisplayName: String?): String {
    if (rawDisplayName.isNullOrBlank()) return DEFAULT_IMPORTED_AUDIO_NAME
    val fileName = rawDisplayName.substringAfterLast('/').substringAfterLast('\\').trimEnd()
    if (fileName.isBlank()) return DEFAULT_IMPORTED_AUDIO_NAME
    val dotIndex = fileName.lastIndexOf('.')
    val withoutExtension = if (dotIndex > 0) fileName.substring(0, dotIndex).trim() else fileName.trim()
    return withoutExtension.ifEmpty { DEFAULT_IMPORTED_AUDIO_NAME }
}

internal fun AudioFileAvailability.toPreviewErrorMessage(): String? = when (this) {
    is AudioFileAvailability.Readable -> null
    AudioFileAvailability.Missing ->
        "저장된 오디오 파일을 찾을 수 없어 미리 듣기를 할 수 없습니다."
    AudioFileAvailability.UnreadableOrCorrupted ->
        "저장된 오디오 파일이 손상되었거나 읽을 수 없어 미리 듣기를 할 수 없습니다."
    AudioFileAvailability.InvalidStorageKey ->
        "저장된 음원 경로가 올바르지 않아 미리 듣기를 할 수 없습니다."
}

internal fun AudioFileAvailability.toLibraryWarningMessage(): String? = when (this) {
    is AudioFileAvailability.Readable -> null
    AudioFileAvailability.Missing ->
        "음원 파일이 유실되었습니다. 미리 듣기를 할 수 없으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
    AudioFileAvailability.UnreadableOrCorrupted ->
        "음원 파일이 손상되었거나 읽을 수 없습니다. 미리 듣기를 할 수 없으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
    AudioFileAvailability.InvalidStorageKey ->
        "음원 파일 경로가 올바르지 않습니다. 미리 듣기를 할 수 없으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
}

internal fun AudioFileAvailability.toEditorWarningMessage(): String? = when (this) {
    is AudioFileAvailability.Readable -> null
    AudioFileAvailability.Missing ->
        "저장된 오디오 파일을 찾을 수 없어 미리 듣기를 할 수 없습니다. 이름과 재생 구간은 수정할 수 있으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
    AudioFileAvailability.UnreadableOrCorrupted ->
        "저장된 오디오 파일이 손상되었거나 읽을 수 없어 미리 듣기를 할 수 없습니다. 이름과 재생 구간은 수정할 수 있으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
    AudioFileAvailability.InvalidStorageKey ->
        "저장된 음원 경로가 올바르지 않아 미리 듣기를 할 수 없습니다. 이름과 재생 구간은 수정할 수 있으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
}

internal fun AudioFileAvailability.toBellCardWarningMessage(): String? = when (this) {
    is AudioFileAvailability.Readable -> null
    AudioFileAvailability.Missing ->
        "음원 파일이 유실되어 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
    AudioFileAvailability.UnreadableOrCorrupted ->
        "음원 파일이 손상되었거나 읽을 수 없어 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
    AudioFileAvailability.InvalidStorageKey ->
        "음원 파일 경로가 올바르지 않아 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
}

internal fun AudioFileAvailability.toBellEditorWarningMessage(): String? = when (this) {
    is AudioFileAvailability.Readable -> null
    AudioFileAvailability.Missing -> "음원 파일 유실 · 재생 시 기본 알람음 사용"
    AudioFileAvailability.UnreadableOrCorrupted -> "음원 파일 손상 또는 읽기 불가 · 재생 시 기본 알람음 사용"
    AudioFileAvailability.InvalidStorageKey -> "음원 경로 오류 · 재생 시 기본 알람음 사용"
}

internal suspend fun queryAudioDisplayName(
    context: Context,
    uri: Uri,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
): String = withContext(ioDispatcher) {
    val displayName = try {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val columnIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (columnIndex >= 0 && cursor.moveToFirst()) cursor.getString(columnIndex) else null
        }
    } catch (_: Exception) {
        null
    }
    suggestAudioNameFromDisplayName(displayName ?: uri.lastPathSegment)
}

internal fun formatEditableSeconds(millis: Long): String {
    require(millis >= 0L) { "millis must be non-negative: $millis" }
    if (millis % TIME_EDIT_STEP_MILLIS == 0L) {
        return formatSecondsTenths(millis)
    }
    val seconds = millis / 1_000L
    val fractional = (millis % 1_000L).toString().padStart(3, '0').trimEnd('0')
    return "$seconds.$fractional"
}

internal fun formatAudioDurationKorean(millis: Long): String {
    require(millis >= 0L) { "millis must be non-negative: $millis" }
    if (millis < 60_000L) {
        return "${formatEditableSeconds(millis)}초"
    }
    val minutes = millis / 60_000L
    val remainingMillis = millis % 60_000L
    return if (remainingMillis == 0L) {
        "${minutes}분"
    } else {
        "${minutes}분 ${formatEditableSeconds(remainingMillis)}초"
    }
}

internal fun formatAudioClipRangeKorean(
    startOffsetMillis: Long,
    playbackDurationMillis: Long
): String {
    val endOffsetMillis = startOffsetMillis + playbackDurationMillis
    return "${formatAudioDurationKorean(startOffsetMillis)} ~ ${formatAudioDurationKorean(endOffsetMillis)}"
}

internal fun formatBellAudioSummary(
    audioAssetId: Long?,
    assetsById: Map<Long, AudioAsset>
): String {
    if (audioAssetId == null) return SYSTEM_DEFAULT_AUDIO_SUMMARY
    val asset = assetsById[audioAssetId] ?: return SYSTEM_DEFAULT_AUDIO_SUMMARY
    return "${asset.name} · ${formatAudioDurationKorean(asset.playbackDurationMillis)}"
}

internal fun formatBellVolumeSummary(volume: Int): String =
    if (volume <= MIN_BELL_VOLUME) "음량 0% (무음)" else "음량 ${volume}%"

internal data class AudioEditorValidation(
    val validName: String? = null,
    val nameError: String? = null,
    val parsedStartOffsetMillis: Long? = null,
    val startError: String? = null,
    val parsedPlaybackDurationMillis: Long? = null,
    val durationError: String? = null,
    val validClip: AudioClip? = null
) {
    val canPreview: Boolean
        get() = validClip != null

    val canSave: Boolean
        get() = validName != null && validClip != null
}

internal fun validateAudioEditorInput(
    name: String,
    startText: String,
    durationText: String,
    originalDurationMillis: Long
): AudioEditorValidation {
    val nameResult = validateAudioAssetName(name)
    val validName = (nameResult as? AudioAssetResult.Success)?.value
    val nameError = (nameResult as? AudioAssetResult.Failure)?.error?.toKoreanMessage()

    var parsedStart: Long? = null
    var startError: String? = null
    val trimmedStart = startText.trim()
    if (trimmedStart.isEmpty()) {
        startError = "시작 위치를 입력해 주세요."
    } else {
        when (val startResult = parseTimeTenthsToMillis(trimmedStart)) {
            is AudioAssetResult.Failure -> {
                startError = when (startResult.error) {
                    AudioAssetError.UnsupportedTimeStep -> "시작 위치는 0.1초 단위로 입력해 주세요."
                    else -> "올바른 시간 형식으로 입력해 주세요 (예: 0.0 또는 01:30.5)."
                }
            }
            is AudioAssetResult.Success -> {
                val startMs = startResult.value
                when {
                    originalDurationMillis <= 0L -> {
                        startError = AudioAssetError.InvalidOriginalDuration.toKoreanMessage()
                    }
                    startMs < 0L -> {
                        startError = AudioAssetError.NegativeStartOffset.toKoreanMessage()
                    }
                    startMs >= originalDurationMillis -> {
                        startError = "시작 위치는 원본 전체 길이(${formatAudioDurationKorean(originalDurationMillis)})보다 작아야 합니다."
                    }
                    else -> {
                        parsedStart = startMs
                    }
                }
            }
        }
    }

    var parsedDuration: Long? = null
    var durationError: String? = null
    val trimmedDuration = durationText.trim()
    if (trimmedDuration.isEmpty()) {
        durationError = "재생 지속 시간을 입력해 주세요."
    } else {
        val remainingMillis = parsedStart?.let { originalDurationMillis - it }
        val exactRemainingMatch = remainingMillis != null &&
            remainingMillis > 0L &&
            remainingMillis <= MAX_PLAYBACK_DURATION_MILLIS &&
            remainingMillis % TIME_EDIT_STEP_MILLIS != 0L &&
            trimmedDuration == formatEditableSeconds(remainingMillis)
        if (exactRemainingMatch) {
            parsedDuration = remainingMillis
        } else {
            when (val durationResult = parseTimeTenthsToMillis(trimmedDuration)) {
                is AudioAssetResult.Failure -> {
                    durationError = when (durationResult.error) {
                        AudioAssetError.UnsupportedTimeStep -> "재생 지속 시간은 0.1초 단위로 입력해 주세요."
                        else -> "올바른 시간 형식으로 입력해 주세요 (예: 5.0 또는 05:00.0)."
                    }
                }
                is AudioAssetResult.Success -> {
                    val durationMs = durationResult.value
                    when {
                        durationMs <= 0L -> {
                            durationError = AudioAssetError.NonPositivePlaybackDuration.toKoreanMessage()
                        }
                        durationMs > MAX_PLAYBACK_DURATION_MILLIS -> {
                            durationError = AudioAssetError.PlaybackDurationExceedsLimit().toKoreanMessage()
                        }
                        else -> {
                            parsedDuration = durationMs
                        }
                    }
                }
            }
        }
    }

    var validClip: AudioClip? = null
    if (parsedStart != null && parsedDuration != null && startError == null && durationError == null) {
        when (val clipResult = validateAudioClip(originalDurationMillis, parsedStart, parsedDuration)) {
            is AudioAssetResult.Success -> {
                validClip = clipResult.value
            }
            is AudioAssetResult.Failure -> {
                durationError = when (clipResult.error) {
                    AudioAssetError.ClipExceedsOriginalDuration ->
                        "시작 위치와 재생 지속 시간의 합이 원본 전체 길이(${formatAudioDurationKorean(originalDurationMillis)})를 초과할 수 없습니다."
                    else -> clipResult.error.toKoreanMessage()
                }
            }
        }
    }

    return AudioEditorValidation(
        validName = validName,
        nameError = nameError,
        parsedStartOffsetMillis = parsedStart,
        startError = startError,
        parsedPlaybackDurationMillis = parsedDuration,
        durationError = durationError,
        validClip = validClip
    )
}
