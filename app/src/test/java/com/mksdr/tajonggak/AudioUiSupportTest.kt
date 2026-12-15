package com.mksdr.tajonggak

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioUiSupportTest {
    @Test
    fun displayNameSuggestionStripsExtensionPathsAndFallsBackForBlanks() {
        assertEquals("학교 종소리", suggestAudioNameFromDisplayName("학교 종소리.mp3"))
        assertEquals("수능.예비령.v2", suggestAudioNameFromDisplayName("수능.예비령.v2.flac"))
        assertEquals("morning_bell", suggestAudioNameFromDisplayName("primary:Music/morning_bell.wav"))
        assertEquals("no_extension", suggestAudioNameFromDisplayName("no_extension"))
        assertEquals(".hidden", suggestAudioNameFromDisplayName(".hidden"))
        assertEquals(DEFAULT_IMPORTED_AUDIO_NAME, suggestAudioNameFromDisplayName(null))
        assertEquals(DEFAULT_IMPORTED_AUDIO_NAME, suggestAudioNameFromDisplayName(""))
        assertEquals(DEFAULT_IMPORTED_AUDIO_NAME, suggestAudioNameFromDisplayName("   "))
        assertEquals(DEFAULT_IMPORTED_AUDIO_NAME, suggestAudioNameFromDisplayName("   .mp3"))
    }

    @Test
    fun durationAndSummaryFormattersHandleTenthsMinutesSub100msAndVolumes() {
        assertEquals("0.0", formatEditableSeconds(0L))
        assertEquals("0.05", formatEditableSeconds(50L))
        assertEquals("0.25", formatEditableSeconds(250L))
        assertEquals("3.25", formatEditableSeconds(3_250L))
        assertEquals("5.0", formatEditableSeconds(5_000L))
        assertEquals("300.0", formatEditableSeconds(300_000L))

        assertEquals("0.05초", formatAudioDurationKorean(50L))
        assertEquals("5.0초", formatAudioDurationKorean(5_000L))
        assertEquals("12.3초", formatAudioDurationKorean(12_300L))
        assertEquals("1분", formatAudioDurationKorean(60_000L))
        assertEquals("1분 30.5초", formatAudioDurationKorean(90_500L))
        assertEquals("5분", formatAudioDurationKorean(300_000L))

        assertEquals("1.2초 ~ 6.2초", formatAudioClipRangeKorean(1_200L, 5_000L))
        assertEquals("음량 0% (무음)", formatBellVolumeSummary(0))
        assertEquals("음량 65%", formatBellVolumeSummary(65))
        assertEquals("음량 100%", formatBellVolumeSummary(100))

        val asset = AudioAsset(
            id = 7L,
            name = "1교시 종",
            storageKey = "asset_1.audio",
            mimeType = "audio/mpeg",
            originalDurationMillis = 20_000L,
            startOffsetMillis = 1_000L,
            playbackDurationMillis = 12_500L,
            fileSizeBytes = 1024L,
            createdAt = 1L,
            updatedAt = 1L
        )
        assertEquals(SYSTEM_DEFAULT_AUDIO_SUMMARY, formatBellAudioSummary(null, mapOf(7L to asset)))
        assertEquals("1교시 종 · 12.5초", formatBellAudioSummary(7L, mapOf(7L to asset)))
        assertEquals(SYSTEM_DEFAULT_AUDIO_SUMMARY, formatBellAudioSummary(99L, mapOf(7L to asset)))
    }

    @Test
    fun editorValidationEnforcesNameTenthsFiveMinuteLimitAndOriginalDurationBounds() {
        // Valid 5-minute clip using mm:ss.t format on a 10-minute audio.
        val validFiveMin = validateAudioEditorInput(
            name = "  모의고사 종  ",
            startText = "01:30.5",
            durationText = "05:00.0",
            originalDurationMillis = 600_000L
        )
        assertEquals("모의고사 종", validFiveMin.validName)
        assertEquals(AudioClip(90_500L, 300_000L), validFiveMin.validClip)
        assertTrue(validFiveMin.canPreview)
        assertTrue(validFiveMin.canSave)
        assertNull(validFiveMin.nameError)
        assertNull(validFiveMin.startError)
        assertNull(validFiveMin.durationError)

        // Blank name disables Save but still allows clip preview.
        val blankName = validateAudioEditorInput(
            name = "   ",
            startText = "0.0",
            durationText = "5.0",
            originalDurationMillis = 10_000L
        )
        assertNotNull(blankName.nameError)
        assertTrue(blankName.canPreview)
        assertFalse(blankName.canSave)

        // Duration exceeding 5-minute upper bound (300.1s) is rejected.
        val overFiveMin = validateAudioEditorInput(
            name = "긴 음원",
            startText = "0.0",
            durationText = "300.1",
            originalDurationMillis = 600_000L
        )
        assertTrue(overFiveMin.durationError?.contains("5분") == true)
        assertFalse(overFiveMin.canPreview)
        assertFalse(overFiveMin.canSave)

        // Non-positive duration (0.0s) is rejected.
        val zeroDuration = validateAudioEditorInput(
            name = "무음 길이",
            startText = "0.0",
            durationText = "0.0",
            originalDurationMillis = 10_000L
        )
        assertNotNull(zeroDuration.durationError)
        assertFalse(zeroDuration.canSave)

        // Start + duration exceeding original duration is rejected.
        val exceedsOriginal = validateAudioEditorInput(
            name = "범위 초과",
            startText = "8.0",
            durationText = "5.0",
            originalDurationMillis = 10_000L
        )
        assertTrue(exceedsOriginal.durationError?.contains("원본 전체 길이") == true)
        assertFalse(exceedsOriginal.canSave)

        // Start >= original duration is rejected.
        val startOutOfRange = validateAudioEditorInput(
            name = "시작 초과",
            startText = "10.0",
            durationText = "1.0",
            originalDurationMillis = 10_000L
        )
        assertNotNull(startOutOfRange.startError)
        assertFalse(startOutOfRange.canSave)

        // Non-0.1s step is rejected when not matching exact remaining end segment.
        val badStep = validateAudioEditorInput(
            name = "단위 오류",
            startText = "0.0",
            durationText = "1.25",
            originalDurationMillis = 10_000L
        )
        assertTrue(badStep.durationError?.contains("0.1초") == true)
        assertFalse(badStep.canSave)

        // Exact non-100ms remaining end segment and sub-100ms audio are accepted.
        val nonMultipleEnd = validateAudioEditorInput(
            name = "끝 구간",
            startText = "5.0",
            durationText = "0.25",
            originalDurationMillis = 5_250L
        )
        assertEquals(AudioClip(5_000L, 250L), nonMultipleEnd.validClip)
        assertTrue(nonMultipleEnd.canSave)

        val sub100ms = validateAudioEditorInput(
            name = "초단음",
            startText = "0.0",
            durationText = "0.05",
            originalDurationMillis = 50L
        )
        assertEquals(AudioClip(0L, 50L), sub100ms.validClip)
        assertTrue(sub100ms.canSave)
    }

    @Test
    fun allAudioAssetErrorsProduceNonBlankKoreanMessages() {
        val allErrors = listOf(
            AudioAssetError.BlankName,
            AudioAssetError.InvalidOriginalDuration,
            AudioAssetError.NegativeStartOffset,
            AudioAssetError.StartOffsetOutOfRange,
            AudioAssetError.NonPositivePlaybackDuration,
            AudioAssetError.PlaybackDurationExceedsLimit(),
            AudioAssetError.ClipExceedsOriginalDuration,
            AudioAssetError.InvalidVolume(-1),
            AudioAssetError.InvalidTimeFormat,
            AudioAssetError.UnsupportedTimeStep,
            AudioAssetError.SourceUnreadable,
            AudioAssetError.UnsupportedFormat,
            AudioAssetError.CorruptedAudio,
            AudioAssetError.InsufficientStorage,
            AudioAssetError.IoFailure,
            AudioAssetError.DatabaseFailure,
            AudioAssetError.AssetNotFound,
            AudioAssetError.MissingFile
        )
        for (error in allErrors) {
            val message = error.toKoreanMessage()
            assertTrue("Expected non-blank message for $error", message.isNotBlank())
        }
    }

    @Test
    fun systemDefaultSummaryDerivesFromConstantAndAvailabilityMessagesAreDistinct() {
        assertEquals("5초", SYSTEM_DEFAULT_DURATION_LABEL)
        assertEquals("시스템 기본 알람음 · 5초", SYSTEM_DEFAULT_AUDIO_SUMMARY)

        val readable = AudioFileAvailability.Readable(java.io.File("ok.audio"), 128L)
        assertNull(readable.toPreviewErrorMessage())
        assertNull(readable.toLibraryWarningMessage())
        assertNull(readable.toEditorWarningMessage())
        assertNull(readable.toBellCardWarningMessage())
        assertNull(readable.toBellEditorWarningMessage())

        val unavailableStates = listOf(
            AudioFileAvailability.Missing,
            AudioFileAvailability.UnreadableOrCorrupted,
            AudioFileAvailability.InvalidStorageKey
        )
        val previewMessages = unavailableStates.mapNotNull { it.toPreviewErrorMessage() }
        val libraryWarnings = unavailableStates.mapNotNull { it.toLibraryWarningMessage() }
        assertEquals(3, previewMessages.distinct().size)
        assertEquals(3, libraryWarnings.distinct().size)
        assertTrue(AudioFileAvailability.Missing.toPreviewErrorMessage()?.contains("찾을 수 없어") == true)
        assertTrue(AudioFileAvailability.UnreadableOrCorrupted.toPreviewErrorMessage()?.contains("손상되었거나") == true)
        assertTrue(AudioFileAvailability.InvalidStorageKey.toPreviewErrorMessage()?.contains("경로") == true)
    }
}
