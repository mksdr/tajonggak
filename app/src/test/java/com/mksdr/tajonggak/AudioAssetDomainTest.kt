package com.mksdr.tajonggak

import java.io.IOException
import java.io.SyncFailedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioAssetDomainTest {
    @Test
    fun domainConstantsMatchSpecification() {
        assertEquals(5_000L, DEFAULT_PLAYBACK_DURATION_MILLIS)
        assertEquals(300_000L, MAX_PLAYBACK_DURATION_MILLIS)
        assertEquals(100L, TIME_EDIT_STEP_MILLIS)
        assertEquals(0, MIN_BELL_VOLUME)
        assertEquals(100, MAX_BELL_VOLUME)
        assertEquals(100, DEFAULT_BELL_VOLUME)
    }

    @Test
    fun nameValidationTrimsAndRejectsBlankInput() {
        assertEquals(AudioAssetResult.Success("학교 종소리"), validateAudioAssetName("  학교 종소리  "))
        assertEquals(AudioAssetResult.Failure(AudioAssetError.BlankName), validateAudioAssetName(""))
        assertEquals(AudioAssetResult.Failure(AudioAssetError.BlankName), validateAudioAssetName("   \t\n "))
    }

    @Test
    fun defaultClipCalculatesFiveSecondsCapAndShorterOriginalDuration() {
        assertEquals(
            AudioAssetResult.Success(AudioClip(startOffsetMillis = 0L, playbackDurationMillis = 5_000L)),
            calculateDefaultAudioClip(5_000L)
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(startOffsetMillis = 0L, playbackDurationMillis = 5_000L)),
            calculateDefaultAudioClip(600_000L)
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(startOffsetMillis = 0L, playbackDurationMillis = 3_250L)),
            calculateDefaultAudioClip(3_250L)
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(startOffsetMillis = 0L, playbackDurationMillis = 50L)),
            calculateDefaultAudioClip(50L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration),
            calculateDefaultAudioClip(0L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration),
            calculateDefaultAudioClip(-100L)
        )
    }

    @Test
    fun clipValidationAcceptsValidRangesAndRejectsInvalidBounds() {
        assertEquals(
            AudioAssetResult.Success(AudioClip(1_000L, 4_000L)),
            validateAudioClip(originalDurationMillis = 5_000L, startOffsetMillis = 1_000L, playbackDurationMillis = 4_000L)
        )
        // Sub-100ms audio and non-100ms end segment are valid.
        assertEquals(
            AudioAssetResult.Success(AudioClip(0L, 50L)),
            validateAudioClip(originalDurationMillis = 50L, startOffsetMillis = 0L, playbackDurationMillis = 50L)
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(5_000L, 250L)),
            validateAudioClip(originalDurationMillis = 5_250L, startOffsetMillis = 5_000L, playbackDurationMillis = 250L)
        )

        // Invalid original duration.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration),
            validateAudioClip(originalDurationMillis = 0L, startOffsetMillis = 0L, playbackDurationMillis = 100L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration),
            validateAudioClip(originalDurationMillis = -1L, startOffsetMillis = 0L, playbackDurationMillis = 100L)
        )

        // Negative or out-of-range start offset.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.NegativeStartOffset),
            validateAudioClip(originalDurationMillis = 10_000L, startOffsetMillis = -100L, playbackDurationMillis = 1_000L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.StartOffsetOutOfRange),
            validateAudioClip(originalDurationMillis = 10_000L, startOffsetMillis = 10_000L, playbackDurationMillis = 100L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.StartOffsetOutOfRange),
            validateAudioClip(originalDurationMillis = 10_000L, startOffsetMillis = Long.MAX_VALUE, playbackDurationMillis = 100L)
        )

        // Non-positive playback duration.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.NonPositivePlaybackDuration),
            validateAudioClip(originalDurationMillis = 10_000L, startOffsetMillis = 0L, playbackDurationMillis = 0L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.NonPositivePlaybackDuration),
            validateAudioClip(originalDurationMillis = 10_000L, startOffsetMillis = 0L, playbackDurationMillis = -100L)
        )

        // Clip exceeds original duration without Long overflow.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.ClipExceedsOriginalDuration),
            validateAudioClip(originalDurationMillis = 5_250L, startOffsetMillis = 5_000L, playbackDurationMillis = 251L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.ClipExceedsOriginalDuration),
            validateAudioClip(originalDurationMillis = 10_000L, startOffsetMillis = 6_000L, playbackDurationMillis = 5_000L)
        )

        // Misaligned 100ms edit step rejected unless duration ends at originalDurationMillis.
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep),
            validateAudioClip(originalDurationMillis = 5_250L, startOffsetMillis = 150L, playbackDurationMillis = 1_000L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep),
            validateAudioClip(originalDurationMillis = 5_250L, startOffsetMillis = 0L, playbackDurationMillis = 150L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep),
            validateAudioClip(originalDurationMillis = 5_250L, startOffsetMillis = 5_050L, playbackDurationMillis = 200L)
        )
        // Non-100ms duration reaching exact end from a 100ms-aligned start is allowed.
        assertEquals(
            AudioAssetResult.Success(AudioClip(5_200L, 50L)),
            validateAudioClip(originalDurationMillis = 5_250L, startOffsetMillis = 5_200L, playbackDurationMillis = 50L)
        )
    }

    @Test
    fun clipValidationEnforcesFiveMinuteMaxPlaybackBoundary() {
        assertEquals(
            AudioAssetResult.Success(AudioClip(0L, 300_000L)),
            validateAudioClip(
                originalDurationMillis = 600_000L,
                startOffsetMillis = 0L,
                playbackDurationMillis = 300_000L
            )
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(120_000L, 300_000L)),
            validateAudioClip(
                originalDurationMillis = 420_000L,
                startOffsetMillis = 120_000L,
                playbackDurationMillis = 300_000L
            )
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.PlaybackDurationExceedsLimit(300_000L)),
            validateAudioClip(
                originalDurationMillis = 600_000L,
                startOffsetMillis = 0L,
                playbackDurationMillis = 300_100L
            )
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.PlaybackDurationExceedsLimit(300_000L)),
            validateAudioClip(
                originalDurationMillis = 600_000L,
                startOffsetMillis = 0L,
                playbackDurationMillis = 300_001L
            )
        )
    }

    @Test
    fun tenthsTimeParsingAndFormattingHandleValidAndInvalidInputs() {
        assertEquals(AudioAssetResult.Success(0L), parseTimeTenthsToMillis("0"))
        assertEquals(AudioAssetResult.Success(0L), parseTimeTenthsToMillis("0.0"))
        assertEquals(AudioAssetResult.Success(100L), parseTimeTenthsToMillis("0.1"))
        assertEquals(AudioAssetResult.Success(5_000L), parseTimeTenthsToMillis("5"))
        assertEquals(AudioAssetResult.Success(5_000L), parseTimeTenthsToMillis(" 5.0 "))
        assertEquals(AudioAssetResult.Success(12_300L), parseTimeTenthsToMillis("12.3"))
        assertEquals(AudioAssetResult.Success(300_000L), parseTimeTenthsToMillis("300.0"))
        assertEquals(AudioAssetResult.Success(5_000L), parseTimeTenthsToMillis("0:05.0"))
        assertEquals(AudioAssetResult.Success(65_200L), parseTimeTenthsToMillis("1:05.2"))
        assertEquals(AudioAssetResult.Success(300_000L), parseTimeTenthsToMillis("05:00.0"))
        assertEquals(AudioAssetResult.Success(300_000L), parseTimeTenthsToMillis("5:00"))

        assertEquals(AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep), parseTimeTenthsToMillis("1.25"))
        assertEquals(AudioAssetResult.Failure(AudioAssetError.UnsupportedTimeStep), parseTimeTenthsToMillis("0:05.25"))

        for (invalid in listOf("", "   ", "-0.1", "+1.0", "abc", "1.", ".5", "1.2.3", "0:60.0", "1:2:3", "99999999999999999999")) {
            assertEquals(
                "Expected InvalidTimeFormat for '$invalid'",
                AudioAssetResult.Failure(AudioAssetError.InvalidTimeFormat),
                parseTimeTenthsToMillis(invalid)
            )
        }

        assertEquals("0.0", formatSecondsTenths(0L))
        assertEquals("0.1", formatSecondsTenths(100L))
        assertEquals("5.0", formatSecondsTenths(5_000L))
        assertEquals("12.3", formatSecondsTenths(12_300L))
        assertEquals("300.0", formatSecondsTenths(300_000L))
        assertEquals("5.2", formatSecondsTenths(5_240L))
        assertEquals("5.3", formatSecondsTenths(5_250L))
        assertEquals("0.1", formatSecondsTenths(50L))

        assertEquals("00:00.0", formatMinutesSecondsTenths(0L))
        assertEquals("00:05.0", formatMinutesSecondsTenths(5_000L))
        assertEquals("01:05.3", formatMinutesSecondsTenths(65_300L))
        assertEquals("05:00.0", formatMinutesSecondsTenths(300_000L))
    }

    @Test
    fun normalizationAndSteppingSafelyHandleSub100msAndNonMultipleEndSegments() {
        // Original duration < 100ms: never produces 0ms or exceeds original duration.
        for (original in listOf(1L, 40L, 50L, 99L)) {
            assertEquals(0L, maxStartOffsetMillis(original))
            val normalized = normalizeAudioClip(original, startOffsetMillis = 100L, playbackDurationMillis = 5_000L)
            assertEquals(AudioAssetResult.Success(AudioClip(0L, original)), normalized)
            val clip = (normalized as AudioAssetResult.Success).value
            assertTrue(validateAudioClip(original, clip.startOffsetMillis, clip.playbackDurationMillis) is AudioAssetResult.Success)
            assertEquals(0L, stepStartOffsetMillis(original, 0L, +1))
            assertEquals(original, stepPlaybackDurationMillis(original, 0L, original, +1))
            assertEquals(original, stepPlaybackDurationMillis(original, 0L, original, -1))
        }

        // Original duration not a multiple of 100ms (5,250ms).
        val original = 5_250L
        assertEquals(5_200L, maxStartOffsetMillis(original))
        assertEquals(
            AudioAssetResult.Success(AudioClip(5_000L, 250L)),
            normalizeAudioClip(original, startOffsetMillis = 5_000L, playbackDurationMillis = 5_000L)
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(5_200L, 50L)),
            normalizeAudioClip(original, startOffsetMillis = 5_200L, playbackDurationMillis = 100L)
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(5_200L, 50L)),
            normalizeAudioClip(original, startOffsetMillis = 5_300L, playbackDurationMillis = 500L)
        )
        assertEquals(
            AudioAssetResult.Success(AudioClip(5_000L, 200L)),
            normalizeAudioClip(original, startOffsetMillis = 5_000L, playbackDurationMillis = 180L)
        )

        // Stepping across the non-100ms end boundary.
        assertEquals(200L, stepPlaybackDurationMillis(original, 5_000L, 100L, +1))
        assertEquals(250L, stepPlaybackDurationMillis(original, 5_000L, 200L, +1))
        assertEquals(250L, stepPlaybackDurationMillis(original, 5_000L, 250L, +1))
        assertEquals(200L, stepPlaybackDurationMillis(original, 5_000L, 250L, -1))
        assertEquals(100L, stepPlaybackDurationMillis(original, 5_000L, 200L, -1))
        assertEquals(100L, stepPlaybackDurationMillis(original, 5_000L, 100L, -1))

        // 5-minute cap enforced by normalization.
        assertEquals(
            AudioAssetResult.Success(AudioClip(0L, 300_000L)),
            normalizeAudioClip(600_000L, startOffsetMillis = -500L, playbackDurationMillis = 300_100L)
        )
        assertEquals(
            AudioAssetResult.Failure(AudioAssetError.InvalidOriginalDuration),
            normalizeAudioClip(0L, 0L, 100L)
        )
    }

    @Test
    fun volumeValidationAcceptsZeroThroughHundredAndRejectsOutOfRange() {
        assertTrue(isValidBellVolume(0))
        assertTrue(isValidBellVolume(50))
        assertTrue(isValidBellVolume(100))
        assertFalse(isValidBellVolume(-1))
        assertFalse(isValidBellVolume(101))

        assertEquals(AudioAssetResult.Success(0), validateBellVolume(0))
        assertEquals(AudioAssetResult.Success(100), validateBellVolume(100))
        assertEquals(AudioAssetResult.Failure(AudioAssetError.InvalidVolume(-1)), validateBellVolume(-1))
        assertEquals(AudioAssetResult.Failure(AudioAssetError.InvalidVolume(101)), validateBellVolume(101))
    }

    @Test
    fun storageKeyAndInsufficientStorageHelpersValidateInputs() {
        assertTrue(isValidStorageKey("asset_0123456789abcdef.audio"))
        assertFalse(isValidStorageKey(""))
        assertFalse(isValidStorageKey("import_123.tmp"))
        assertFalse(isValidStorageKey("../escape.audio"))
        assertFalse(isValidStorageKey("sub/file.audio"))
        assertFalse(isValidStorageKey("sub\\file.audio"))
        assertFalse(isValidStorageKey(".hidden"))

        assertTrue(isInsufficientStorageError(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(isInsufficientStorageError(RuntimeException("outer", IOException("No space left on device"))))
        assertTrue(isInsufficientStorageError(IOException("There is not enough space on the disk")))
        assertFalse(isInsufficientStorageError(IOException("Permission denied")))

        assertTrue(isUnsupportedSyncError(IOException("fsync failed: EINVAL (Invalid argument)")))
        assertTrue(isUnsupportedSyncError(IOException("ENOTSUP: Operation not supported")))
        assertTrue(isUnsupportedSyncError(IOException("EOPNOTSUPP")))
        assertTrue(isUnsupportedSyncError(IOException("ENOSYS: Function not implemented")))
        assertFalse(isUnsupportedSyncError(SyncFailedException("sync failed")))
        assertFalse(isUnsupportedSyncError(IOException("EIO: Input/output error")))
        assertFalse(isUnsupportedSyncError(IOException("ENOSPC: No space left on device")))
    }

    @Test
    fun playerPrepareFailureDistinguishesUnsupportedCodecFromCorruptedAudio() {
        val supported = setOf("audio/mpeg", "audio/mp4a-latm", "audio/raw")
        val hasDecoder: (String) -> Boolean = { it in supported }

        assertEquals(
            AudioProbeResult.UnsupportedFormat,
            classifyPlayerPrepareFailure("audio/x-ms-wma", "audio/x-ms-wma", hasDecoder)
        )
        assertEquals(
            AudioProbeResult.UnsupportedFormat,
            classifyPlayerPrepareFailure("audio/ac3", "video/mp4", hasDecoder)
        )
        assertEquals(
            AudioProbeResult.CorruptedAudio,
            classifyPlayerPrepareFailure("audio/mpeg", "audio/mpeg", hasDecoder)
        )
        assertEquals(
            AudioProbeResult.CorruptedAudio,
            classifyPlayerPrepareFailure("audio/raw", "audio/x-wav", hasDecoder)
        )
        assertEquals(
            AudioProbeResult.UnsupportedFormat,
            classifyPlayerPrepareFailure(null, "video/mp4", hasDecoder)
        )
        assertEquals(
            AudioProbeResult.UnsupportedFormat,
            classifyPlayerPrepareFailure(null, "audio/x-ms-wma", hasDecoder)
        )
        assertEquals(
            AudioProbeResult.CorruptedAudio,
            classifyPlayerPrepareFailure(null, "audio/mpeg", hasDecoder)
        )
    }
}
