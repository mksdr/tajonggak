package com.mksdr.tajonggak

import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AudioPreviewPlayerTest {
    @Test
    fun newerPreviewReleasesPreviousPlayerBeforeStartAndStopReleasesActivePlayer() = runBlocking {
        val events = mutableListOf<String>()
        val first = FakeBellMediaPlayer(
            onStart = { events += "first start" },
            onRelease = { events += "first release" }
        )
        val latest = FakeBellMediaPlayer(
            onStart = { events += "latest start" },
            onRelease = { events += "latest release" }
        )
        val players = listOf(first, latest).iterator()
        val previews = AudioPreviewPlayer(previewAudio { players.next() }, PlaybackCoordinator(), this)

        try {
            previews.play(File("first.audio"))
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.PLAYING } }
            previews.play(File("latest.audio"), startOffsetMillis = 1_500L, volumePercent = 0)
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.PLAYING } }
            assertEquals(listOf("first start", "first release", "latest start"), events)
            assertEquals(1_500L, latest.seekPositionMillis)
            assertEquals(0f to 0f, latest.gain)
            previews.stop()
            assertEquals(AudioPreviewState.IDLE, previews.state.value)
            assertEquals("latest release", events.last())
            assertEquals(1, latest.releaseCount.get())
            assertFalse(players.hasNext())
        } finally {
            previews.stop()
        }
    }

    @Test
    fun previewReportsOpenSeekAndPlaybackFailuresWithoutResolvingFallback() = runBlocking {
        val missing = FakeBellMediaPlayer(onConfigure = { throw FileNotFoundException(it) })
        val seekError = FakeBellMediaPlayer(onSeek = { player, _ -> player.triggerError() })
        val playbackError = FakeBellMediaPlayer()
        val players = listOf(missing, seekError, playbackError).iterator()
        val previews = AudioPreviewPlayer(previewAudio { players.next() }, PlaybackCoordinator(), this)

        try {
            previews.play(File("missing.audio"))
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.FAILED } }
            assertEquals(1, missing.releaseCount.get())
            assertEquals(0, missing.startCount.get())

            previews.play(File("seek-error.audio"), startOffsetMillis = 100L)
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.FAILED } }
            assertEquals(1, seekError.releaseCount.get())
            assertEquals(0, seekError.startCount.get())

            previews.play(File("playback-error.audio"))
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.PLAYING } }
            playbackError.triggerError()
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.FAILED } }
            assertEquals(1, playbackError.releaseCount.get())
            assertEquals(1, playbackError.startCount.get())
            assertFalse(players.hasNext())
        } finally {
            previews.stop()
        }
    }

    @Test
    fun scheduledPlaybackInterruptsPreviewAndRejectsNewPreviewsUntilItFinishes() = runBlocking {
        val events = mutableListOf<String>()
        val preview = FakeBellMediaPlayer(
            onStart = { events += "preview start" },
            onRelease = { events += "preview release" }
        )
        val nextPreview = FakeBellMediaPlayer(onStart = { events += "preview resumed" })
        val players = listOf(preview, nextPreview).iterator()
        val coordinator = PlaybackCoordinator()
        val previews = AudioPreviewPlayer(previewAudio { players.next() }, coordinator, this)
        val finishScheduled = CompletableDeferred<Unit>()
        val scheduledStarted = CompletableDeferred<Unit>()

        try {
            previews.play(File("before.audio"))
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.PLAYING } }
            val scheduled = launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.playScheduled {
                    events += "scheduled start"
                    scheduledStarted.complete(Unit)
                    finishScheduled.await()
                    events += "scheduled end"
                }
            }
            withTimeout(5_000) { scheduledStarted.await() }
            assertEquals(listOf("preview start", "preview release", "scheduled start"), events)
            assertEquals(1, preview.releaseCount.get())

            previews.play(File("during.audio"))
            assertEquals(AudioPreviewState.BLOCKED_BY_SCHEDULED_PLAYBACK, previews.state.value)
            assertEquals(0, nextPreview.startCount.get())
            assertFalse(scheduled.isCompleted)
            finishScheduled.complete(Unit)
            withTimeout(5_000) { scheduled.join() }

            previews.play(File("after.audio"))
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.PLAYING } }
            assertEquals(listOf("scheduled end", "preview resumed"), events.takeLast(2))
            assertFalse(players.hasNext())
        } finally {
            finishScheduled.complete(Unit)
            previews.stop()
        }
    }

    private fun previewAudio(createPlayer: () -> FakeBellMediaPlayer): BellAudioPlayer =
        MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { throw AssertionError("Preview must never use system audio") },
            createPlayer = createPlayer,
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, earlyEnd -> earlyEnd.await() },
            onLogWarning = { _, _ -> }
        )
}
