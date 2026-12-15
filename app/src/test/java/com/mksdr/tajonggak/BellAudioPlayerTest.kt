package com.mksdr.tajonggak

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BellAudioPlayerTest {
    @Test
    fun primaryAlarmPlaysStopsAndReleasesOnce() = runBlocking {
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        var readyCalls = 0
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeBellMediaPlayer().also { created += it } },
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        val fallbackPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> if (key == "ALARM") null else "uri://RINGTONE" },
            createPlayer = { FakeBellMediaPlayer().also { created += it } },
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        var index = 0
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val attempt = index++
                FakeBellMediaPlayer(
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
        val asyncCreated = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        var asyncIndex = 0
        val asyncPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val attempt = asyncIndex++
                FakeBellMediaPlayer(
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        val enteredPrepare = CompletableDeferred<FakeBellMediaPlayer>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                FakeBellMediaPlayer(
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        val enteredPlayback = CompletableDeferred<Unit>()
        val holdPlayback = CompletableDeferred<Unit>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeBellMediaPlayer().also { created += it } },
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeBellMediaPlayer().also { created += it } },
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        var readyCalls = 0
        var fallbackChecks = 0
        var attempt = 0
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val current = attempt++
                FakeBellMediaPlayer(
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
        // Each actual start attempt rechecks the window.
        assertTrue(fallbackChecks >= 2)
        assertEquals(2, created.size)
        assertEquals(1, created[0].releaseCount.get())
        assertEquals(1, created[1].startCount.get())
        assertEquals(1, created[1].stopCount.get())
        assertEquals(1, created[1].releaseCount.get())

        // If canStartNow becomes false after primary start fails (e.g. 60s window expired while preparing fallback), skip fallback start.
        val expiredCreated = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        var expiredAttempt = 0
        var allowStart = true
        val expiredFallbackPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                val current = expiredAttempt++
                FakeBellMediaPlayer(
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        var attempts = 0
        val fallbackPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                if (attempts++ == 0) throw RuntimeException("Primary MediaPlayer init failed")
                FakeBellMediaPlayer().also { created += it }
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        var withinWindow = true
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = { FakeBellMediaPlayer().also { created += it } },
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
        val created = CopyOnWriteArrayList<FakeBellMediaPlayer>()
        val player = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM"),
            resolveSource = { key -> "uri://$key" },
            createPlayer = {
                FakeBellMediaPlayer(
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

    @Test
    fun perceptualGainIncreasesFromExactZeroToExactUnity() {
        val gains = (0..100).map(::bellVolumePercentToGain)
        assertEquals(0.0f, gains.first(), 0.0f)
        assertEquals(1.0f, gains.last(), 0.0f)
        assertTrue(gains[50] < 0.5f)
        assertTrue(gains.zipWithNext().all { (lower, higher) -> lower < higher })
    }

    @Test
    fun alarmRingtoneAndCustomApplyTheSameIndividualGainIncludingSilentPlayback() = runBlocking {
        for (source in listOf("ALARM", "RINGTONE", customFile.path)) {
            for (volume in listOf(0, 50, 100)) {
                val fake = FakeBellMediaPlayer()
                val player = player(
                    createPlayer = { fake },
                    resolveSource = { it.takeIf { it == source } }
                )
                val spec = if (source == customFile.path) customSpec.copy(volumePercent = volume)
                else BellPlaybackSpec(volumePercent = volume)
                var consumeCalls = 0

                assertEquals(BellAudioPlayResult.PLAYED, player.play(spec, onReadyToStart = {
                    consumeCalls++
                    true
                }))
                val gain = bellVolumePercentToGain(volume)
                assertEquals(gain to gain, fake.gain)
                assertEquals(source, fake.configuredSource)
                assertEquals(source != customFile.path, fake.configuredLooping)
                assertEquals(1, consumeCalls)
                assertEquals(1, fake.startCount.get())
                assertEquals(1, fake.releaseCount.get())
            }
        }
    }

    @Test
    fun customAwaitsPreparationAndSeekBeforeStartingDurationAndFinishesAtEof() = runBlocking {
        val events = mutableListOf<String>()
        val seeking = CompletableDeferred<Long>()
        val playing = CompletableDeferred<Long>()
        val fake = FakeBellMediaPlayer(
            onPrepareAsync = { events += "prepare" },
            onSeek = { _, position -> seeking.complete(position) },
            onStart = { events += "start" }
        )
        val player = player(
            createPlayer = { fake },
            awaitPlayback = { duration, earlyEnd ->
                playing.complete(duration)
                earlyEnd.await()
            }
        )
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            player.play(customSpec.copy(durationMillis = MAX_PLAYBACK_DURATION_MILLIS), onReadyToStart = {
                events += "ready"
                true
            })
        }

        try {
            assertEquals(listOf("prepare"), events)
            assertFalse(playing.isCompleted)
            fake.triggerPrepared()
            assertEquals(customSpec.startOffsetMillis, withTimeout(5_000) { seeking.await() })
            assertEquals(listOf("prepare"), events)
            assertFalse(playing.isCompleted)
            fake.triggerSeekComplete()
            assertEquals(MAX_PLAYBACK_DURATION_MILLIS, withTimeout(5_000) { playing.await() })
            assertEquals(listOf("prepare", "ready", "start"), events)
            assertFalse(fake.configuredLooping)
            fake.triggerCompletion()
            assertEquals(BellAudioPlayResult.PLAYED, withTimeout(5_000) { result.await() })
            assertEquals(1, fake.releaseCount.get())
        } finally {
            result.cancel()
        }
    }

    private enum class CustomFailure {
        OPEN, CREATE, PREPARE, PREPARE_CALLBACK, SEEK, SEEK_CALLBACK, START
    }

    @Test
    fun preStartCustomFailuresFallBackInOrderWithFiveSecondsAndOriginalGain() = runBlocking {
        for (failure in CustomFailure.entries) {
            val custom = FakeBellMediaPlayer(
                onConfigure = { if (failure == CustomFailure.OPEN) throw FileNotFoundException(it) },
                onPrepareAsync = {
                    when (failure) {
                        CustomFailure.PREPARE -> throw IOException("prepare")
                        CustomFailure.PREPARE_CALLBACK -> it.triggerError()
                        else -> it.triggerPrepared()
                    }
                },
                onSeek = { fake, _ ->
                    when (failure) {
                        CustomFailure.SEEK -> throw IllegalStateException("seek")
                        CustomFailure.SEEK_CALLBACK -> fake.triggerError()
                        else -> fake.triggerSeekComplete()
                    }
                },
                onStart = { if (failure == CustomFailure.START) throw IllegalStateException("start") }
            )
            val alarm = FakeBellMediaPlayer(onStart = { throw IllegalStateException("default alarm start") })
            val ringtone = FakeBellMediaPlayer()
            val candidates = listOf(custom, alarm, ringtone).iterator()
            val resolved = mutableListOf<String>()
            val durations = mutableListOf<Long>()
            var readyCalls = 0
            val player = player(
                createPlayer = {
                    val candidate = candidates.next()
                    if (candidate === custom && failure == CustomFailure.CREATE) {
                        throw IllegalStateException("initialization")
                    }
                    if (candidate === alarm && failure != CustomFailure.CREATE) {
                        assertEquals(1, custom.releaseCount.get())
                    }
                    if (candidate === ringtone) assertEquals(1, alarm.releaseCount.get())
                    candidate
                },
                resolveSource = { it.also(resolved::add) },
                awaitPlayback = { duration, _ -> durations += duration }
            )
            assertEquals(failure.name, BellAudioPlayResult.PLAYED, player.play(customSpec, onReadyToStart = {
                readyCalls++
                true
            }))
            assertEquals(listOf("ALARM", "RINGTONE"), resolved)
            assertEquals(listOf(DEFAULT_PLAYBACK_DURATION_MILLIS), durations)
            assertEquals(1, readyCalls)
            for (fallback in listOf(alarm, ringtone)) {
                assertEquals(0.25f to 0.25f, fallback.gain)
                assertTrue(fallback.configuredLooping)
                assertEquals(1, fallback.startCount.get())
                assertEquals(1, fallback.releaseCount.get())
            }
        }
    }

    @Test
    fun customFallbackIsBlockedIfWindowExpiresAndNoFurtherSourceStarts() = runBlocking {
        var withinWindow = true
        val custom = FakeBellMediaPlayer(onStart = {
            throw IllegalStateException("custom start")
        })
        val alarm = FakeBellMediaPlayer(onPrepareAsync = {
            withinWindow = false
            it.triggerPrepared()
        })
        val players = listOf(custom, alarm).iterator()
        var readyCalls = 0

        val result = player(createPlayer = { players.next() }).play(
            customSpec,
            onReadyToStart = { ++readyCalls == 1 },
            canStartNow = { withinWindow }
        )

        assertEquals(BellAudioPlayResult.SKIPPED_BEFORE_START, result)
        assertEquals(1, readyCalls)
        assertEquals(0, alarm.startCount.get())
        assertEquals(1, alarm.releaseCount.get())
        assertFalse(players.hasNext())
    }

    @Test
    fun customErrorAfterStartEndsPlaybackWithoutFallback() = runBlocking {
        val custom = FakeBellMediaPlayer()
        val resolved = mutableListOf<String>()
        val player = player(
            createPlayer = { custom },
            resolveSource = { it.also(resolved::add) },
            awaitPlayback = { _, earlyEnd ->
                custom.triggerError()
                withTimeout(5_000) { earlyEnd.await() }
            }
        )

        assertEquals(BellAudioPlayResult.FAILED_AFTER_START, player.play(customSpec, onReadyToStart = { true }))
        assertTrue(resolved.isEmpty())
        assertEquals(1, custom.startCount.get())
        assertEquals(1, custom.stopCount.get())
        assertEquals(1, custom.releaseCount.get())
    }

    @Test
    fun unavailableCustomAlarmAndRingtoneReleaseAndReturnUnavailable() = runBlocking {
        val failures = List(3) { FakeBellMediaPlayer(onPrepareAsync = { it.triggerError() }) }
        val players = failures.iterator()
        val result = player(createPlayer = { players.next() }).play(
            customSpec,
            onReadyToStart = { error("An unavailable source must not consume through the ready gate") }
        )

        assertEquals(BellAudioPlayResult.UNAVAILABLE, result)
        assertEquals(listOf(customFile.path, "ALARM", "RINGTONE"), failures.map { it.configuredSource })
        assertTrue(failures.all { it.startCount.get() == 0 && it.releaseCount.get() == 1 })
    }

    @Test
    fun cancellationDuringCustomPrepareOrSeekReleasesWithoutFallback() = runBlocking {
        for (cancelWhileSeeking in listOf(false, true)) {
            val fake = FakeBellMediaPlayer(
                onPrepareAsync = { if (cancelWhileSeeking) it.triggerPrepared() },
                onSeek = { _, _ -> }
            )
            val player = player(
                createPlayer = { fake },
                resolveSource = { throw AssertionError("Cancelled playback must not resolve fallback") }
            )
            val request = launch(start = CoroutineStart.UNDISPATCHED) {
                player.play(customSpec, onReadyToStart = { error("Cancelled playback must not start") })
            }

            assertEquals(1, fake.prepareAsyncCount.get())
            assertEquals(if (cancelWhileSeeking) customSpec.startOffsetMillis else null, fake.seekPositionMillis)
            request.cancel()
            assertEquals(1, fake.releaseCount.get())
            fake.triggerPrepared()
            fake.triggerSeekComplete()
            fake.triggerError()
            withTimeout(5_000) { request.join() }
            assertEquals(0, fake.startCount.get())
            assertEquals(1, fake.releaseCount.get())
        }
    }

    private val customFile = File("bell.audio")
    private val customSpec = BellPlaybackSpec(
        source = BellAudioSource.CustomFile(customFile),
        startOffsetMillis = 1_200L,
        durationMillis = 45_000L,
        volumePercent = 50
    )

    private fun player(
        createPlayer: () -> FakeBellMediaPlayer,
        resolveSource: (String) -> String? = { it },
        awaitPlayback: suspend (Long, CompletableDeferred<Unit>) -> Unit = { _, _ -> }
    ): BellAudioPlayer = MediaPlayerBellAudioPlayer(
        sourceKeys = listOf("ALARM", "RINGTONE"),
        resolveSource = resolveSource,
        createPlayer = createPlayer,
        ioDispatcher = Dispatchers.Unconfined,
        awaitPlayback = awaitPlayback,
        onLogWarning = { _, _ -> }
    )
}
