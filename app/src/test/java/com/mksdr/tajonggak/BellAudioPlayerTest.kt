package com.mksdr.tajonggak

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BellAudioPlayerTest {
    private class FakeMediaPlayer(
        private val onConfigure: (String) -> Unit = {},
        private val onPrepareAsync: (FakeMediaPlayer) -> Unit = { it.triggerPrepared() },
        private val onStart: () -> Unit = {},
        private val onStop: () -> Unit = {},
        private val onRelease: () -> Unit = {}
    ) : BellMediaPlayer<String> {
        var configuredSource: String? = null
            private set
        var configuredLooping: Boolean = false
            private set
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)
        val prepareAsyncCount = AtomicInteger(0)

        private var onPreparedListener: (() -> Unit)? = null
        private var onErrorListener: ((Int, Int) -> Boolean)? = null
        private var onCompletionListener: (() -> Unit)? = null

        override fun configure(source: String, looping: Boolean) {
            configuredSource = source
            configuredLooping = looping
            onConfigure(source)
        }

        override fun setOnPreparedListener(listener: () -> Unit) {
            onPreparedListener = listener
        }

        override fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean) {
            onErrorListener = listener
        }

        override fun setOnCompletionListener(listener: () -> Unit) {
            onCompletionListener = listener
        }

        override fun prepareAsync() {
            prepareAsyncCount.incrementAndGet()
            onPrepareAsync(this)
        }

        override fun start() {
            startCount.incrementAndGet()
            onStart()
        }

        override fun stop() {
            stopCount.incrementAndGet()
            onStop()
        }

        override fun release() {
            releaseCount.incrementAndGet()
            onRelease()
        }

        fun triggerPrepared() {
            onPreparedListener?.invoke()
        }

        fun triggerError(what: Int = 1, extra: Int = -1) {
            onErrorListener?.invoke(what, extra)
        }

        fun triggerCompletion() {
            onCompletionListener?.invoke()
        }
    }

    @Test
    fun primaryAlarmPlaysStopsAndReleasesOnce() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        var readyCalls = 0
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeMediaPlayer().also { created += it } },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        val result = player.play(
            onReadyToStart = {
                readyCalls += 1
                true
            }
        )

        assertEquals(BellAudioPlayResult.PLAYED, result)
        assertEquals(1, readyCalls)
        assertEquals(1, created.size)
        val primary = created.single()
        assertEquals("uri://ALARM", primary.configuredSource)
        assertTrue(primary.configuredLooping)
        assertEquals(1, primary.prepareAsyncCount.get())
        assertEquals(1, primary.startCount.get())
        assertEquals(1, primary.stopCount.get())
        assertEquals(1, primary.releaseCount.get())
    }

    @Test
    fun nullPrimaryUriFallsBackToRingtoneAndBothNullReturnsUnavailable() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        val fallbackPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> if (key == "ALARM") null else "uri://RINGTONE" },
            createPlayer = { FakeMediaPlayer().also { created += it } },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        assertEquals(BellAudioPlayResult.PLAYED, fallbackPlayer.play(onReadyToStart = { true }))
        assertEquals(1, created.size)
        assertEquals("uri://RINGTONE", created.single().configuredSource)
        assertEquals(1, created.single().releaseCount.get())

        val unavailablePlayer = MediaPlayerBellAudioPlayer<String, String>(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { null },
            createPlayer = { error("Should not instantiate player when all URIs are null") },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        var readyCalled = false
        val result = unavailablePlayer.play(onReadyToStart = {
            readyCalled = true
            true
        })
        assertEquals(BellAudioPlayResult.UNAVAILABLE, result)
        assertFalse(readyCalled)
    }

    @Test
    fun prepareAndDataSourceErrorsFallBackToRingtoneAndReleaseFailedPlayer() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        var index = 0
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val attempt = index++
                FakeMediaPlayer(
                    onConfigure = {
                        if (attempt == 0) throw IOException("Bad alarm source")
                    }
                ).also { created += it }
            },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        assertEquals(BellAudioPlayResult.PLAYED, player.play(onReadyToStart = { true }))
        assertEquals(2, created.size)
        assertEquals(0, created[0].startCount.get())
        assertEquals(0, created[0].stopCount.get())
        assertEquals(1, created[0].releaseCount.get())
        assertEquals("uri://RINGTONE", created[1].configuredSource)
        assertEquals(1, created[1].startCount.get())
        assertEquals(1, created[1].releaseCount.get())

        // Async OnError during prepareAsync also falls back to ringtone.
        val asyncCreated = CopyOnWriteArrayList<FakeMediaPlayer>()
        var asyncIndex = 0
        val asyncPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val attempt = asyncIndex++
                FakeMediaPlayer(
                    onPrepareAsync = { fake ->
                        if (attempt == 0) fake.triggerError() else fake.triggerPrepared()
                    }
                ).also { asyncCreated += it }
            },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        assertEquals(BellAudioPlayResult.PLAYED, asyncPlayer.play(onReadyToStart = { true }))
        assertEquals(2, asyncCreated.size)
        assertEquals(0, asyncCreated[0].startCount.get())
        assertEquals(1, asyncCreated[0].releaseCount.get())
        assertEquals(1, asyncCreated[1].startCount.get())
        assertEquals(1, asyncCreated[1].releaseCount.get())
    }

    @Test
    fun cancellationDuringPrepareReleasesImmediatelyWithoutFallbackAndIgnoresLateCallbacks() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        val enteredPrepare = CompletableDeferred<FakeMediaPlayer>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                FakeMediaPlayer(
                    onPrepareAsync = { fake -> enteredPrepare.complete(fake) }
                ).also { created += it }
            },
            ioDispatcher = Dispatchers.Default,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        var readyCalled = false
        var caughtCancellation = false
        val job = launch {
            try {
                player.play(onReadyToStart = {
                    readyCalled = true
                    true
                })
            } catch (cancelled: CancellationException) {
                caughtCancellation = true
                throw cancelled
            }
        }

        val fake = withTimeout(5_000) { enteredPrepare.await() }
        job.cancel()
        withTimeout(5_000) { job.join() }

        assertTrue(caughtCancellation)
        assertFalse(readyCalled)
        // Must NOT fall back to RINGTONE when cancelled!
        assertEquals(1, created.size)
        assertEquals(0, fake.startCount.get())
        assertEquals(0, fake.stopCount.get())
        assertEquals(1, fake.releaseCount.get())

        // Late OnPrepared and OnError callbacks after cancellation/release are safely ignored.
        fake.triggerPrepared()
        fake.triggerError()
        fake.triggerCompletion()
        assertEquals(0, fake.startCount.get())
        assertEquals(1, fake.releaseCount.get())
    }

    @Test
    fun cancellationDuringPlaybackStopsAndReleasesOnceWithoutFallback() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        val enteredPlayback = CompletableDeferred<Unit>()
        val holdPlayback = CompletableDeferred<Unit>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeMediaPlayer().also { created += it } },
            ioDispatcher = Dispatchers.Default,
            awaitPlayback = { _, _ ->
                enteredPlayback.complete(Unit)
                holdPlayback.await()
            },
            onLogWarning = { _, _ -> }
        )

        var caughtCancellation = false
        val job = launch {
            try {
                player.play(onReadyToStart = { true })
            } catch (cancelled: CancellationException) {
                caughtCancellation = true
                throw cancelled
            }
        }

        withTimeout(5_000) { enteredPlayback.await() }
        job.cancel()
        withTimeout(5_000) { job.join() }

        assertTrue(caughtCancellation)
        assertEquals(1, created.size)
        assertEquals(1, created.single().startCount.get())
        assertEquals(1, created.single().stopCount.get())
        assertEquals(1, created.single().releaseCount.get())
    }

    @Test
    fun readyGateReturningFalseSkipsStartAndDoesNotFallback() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeMediaPlayer().also { created += it } },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        val result = player.play(onReadyToStart = { false })

        assertEquals(BellAudioPlayResult.SKIPPED_BEFORE_START, result)
        assertEquals(1, created.size)
        assertEquals(0, created.single().startCount.get())
        assertEquals(0, created.single().stopCount.get())
        assertEquals(1, created.single().releaseCount.get())
    }

    @Test
    fun startExceptionFallsBackUsingCanStartFallbackWithoutDoubleCallingOnReadyToStart() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        var readyCalls = 0
        var fallbackChecks = 0
        var attempt = 0
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val current = attempt++
                FakeMediaPlayer(
                    onStart = {
                        if (current == 0) throw IllegalStateException("AudioTrack failed")
                    }
                ).also { created += it }
            },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        val result = player.play(
            onReadyToStart = {
                readyCalls += 1
                true
            },
            canStartNow = {
                fallbackChecks += 1
                true
            }
        )

        assertEquals(BellAudioPlayResult.PLAYED, result)
        assertEquals(1, readyCalls)
        // Checked before primary start() (twice: pre-check + inside lock) and before fallback start().
        assertTrue(fallbackChecks >= 2)
        assertEquals(2, created.size)
        assertEquals(1, created[0].releaseCount.get())
        assertEquals(1, created[1].startCount.get())
        assertEquals(1, created[1].stopCount.get())
        assertEquals(1, created[1].releaseCount.get())

        // If canStartNow becomes false after primary start fails (e.g. 60s window expired while preparing fallback), skip fallback start.
        val expiredCreated = CopyOnWriteArrayList<FakeMediaPlayer>()
        var expiredAttempt = 0
        var allowStart = true
        val expiredFallbackPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val current = expiredAttempt++
                FakeMediaPlayer(
                    onStart = {
                        if (current == 0) {
                            allowStart = false
                            throw IllegalStateException("AudioTrack failed")
                        }
                    }
                ).also { expiredCreated += it }
            },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        val skippedResult = expiredFallbackPlayer.play(
            onReadyToStart = { true },
            canStartNow = { allowStart }
        )
        assertEquals(BellAudioPlayResult.SKIPPED_BEFORE_START, skippedResult)
        assertEquals(2, expiredCreated.size)
        assertEquals(0, expiredCreated[1].startCount.get())
        assertEquals(1, expiredCreated[1].releaseCount.get())
    }

    @Test
    fun createPlayerFailureFallsBackToRingtoneAndAllFailuresReturnUnavailable() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        var attempts = 0
        val fallbackPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                if (attempts++ == 0) throw RuntimeException("Primary MediaPlayer init failed")
                FakeMediaPlayer().also { created += it }
            },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        assertEquals(BellAudioPlayResult.PLAYED, fallbackPlayer.play(onReadyToStart = { true }))
        assertEquals(1, created.size)
        assertEquals("uri://RINGTONE", created.single().configuredSource)
        assertEquals(1, created.single().startCount.get())
        assertEquals(1, created.single().releaseCount.get())

        val allFailPlayer = MediaPlayerBellAudioPlayer<String, String>(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { throw RuntimeException("Media server unavailable") },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )
        assertEquals(BellAudioPlayResult.UNAVAILABLE, allFailPlayer.play(onReadyToStart = { true }))
    }

    @Test
    fun primaryStartAbortsWhenCanStartNowBecomesFalseDuringOnReadyToStart() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        var withinWindow = true
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeMediaPlayer().also { created += it } },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        val result = player.play(
            onReadyToStart = {
                // Simulate slow Room/AlarmManager commit crossing the 60s boundary before start().
                withinWindow = false
                true
            },
            canStartNow = { withinWindow }
        )

        assertEquals(BellAudioPlayResult.SKIPPED_BEFORE_START, result)
        assertEquals(1, created.size)
        assertEquals(0, created.single().startCount.get())
        assertEquals(0, created.single().stopCount.get())
        assertEquals(1, created.single().releaseCount.get())
    }

    @Test
    fun midPlaybackErrorExitsEarlyAndToleratesStopAndReleaseExceptions() = runBlocking {
        val created = CopyOnWriteArrayList<FakeMediaPlayer>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                FakeMediaPlayer(
                    onStop = { throw IllegalStateException("Already in error state") },
                    onRelease = { throw RuntimeException("Release failed") }
                ).also { created += it }
            },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, earlyEnd ->
                created.single().triggerError()
                withTimeout(5_000) { earlyEnd.await() }
            },
            onLogWarning = { _, _ -> }
        )

        val result = player.play(onReadyToStart = { true })

        assertEquals(BellAudioPlayResult.PLAYED, result)
        assertEquals(1, created.single().startCount.get())
        assertEquals(1, created.single().stopCount.get())
        assertEquals(1, created.single().releaseCount.get())
    }
}
