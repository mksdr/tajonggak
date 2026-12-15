package com.mksdr.tajonggak

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface BellAudioSource {
    data object SystemDefault : BellAudioSource
    data class CustomFile(val file: File) : BellAudioSource
}

internal enum class BellAudioFallback {
    SYSTEM_DEFAULT,
    NONE
}

internal data class BellPlaybackSpec(
    val durationMillis: Long = DEFAULT_PLAYBACK_DURATION_MILLIS,
    val source: BellAudioSource = BellAudioSource.SystemDefault,
    val startOffsetMillis: Long = 0L,
    val volumePercent: Int = DEFAULT_BELL_VOLUME,
    val customFallback: BellAudioFallback = BellAudioFallback.SYSTEM_DEFAULT
) {
    val looping: Boolean get() = source == BellAudioSource.SystemDefault
}

internal fun bellVolumePercentToGain(volumePercent: Int): Float {
    val fraction = volumePercent.coerceIn(0, 100) / 100f
    return fraction * fraction
}

internal enum class BellAudioPlayResult {
    PLAYED,
    SKIPPED_BEFORE_START,
    FAILED_AFTER_START,
    UNAVAILABLE
}

internal interface BellAudioPlayer {
    /**
     * Prepares and plays audio according to [spec].
     *
     * [onReadyToStart] runs after preparation succeeds and immediately before audio output starts.
     * Returning `false` aborts playback cleanly without starting audio or falling back to other sources.
     *
     * [onReadyToStart] is called at most once across the primary and fallback attempts.
     * [canStartNow] is rechecked immediately before each `MediaPlayer.start()`.
     * [onStarted] runs only after a successful start.
     *
     * Implementations must stop and release underlying resources before returning or propagating
     * [CancellationException].
     */
    suspend fun play(
        spec: BellPlaybackSpec = BellPlaybackSpec(),
        onReadyToStart: suspend () -> Boolean,
        canStartNow: () -> Boolean = { true },
        onStarted: () -> Unit = {}
    ): BellAudioPlayResult
}

internal interface BellMediaPlayer<S : Any> {
    fun configure(source: S, looping: Boolean)
    fun configureCustom(file: File, looping: Boolean)
    fun setVolume(leftGain: Float, rightGain: Float)
    fun setOnPreparedListener(listener: () -> Unit)
    fun setOnSeekCompleteListener(listener: () -> Unit)
    fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean)
    fun setOnCompletionListener(listener: () -> Unit)
    fun prepareAsync()
    fun seekTo(positionMillis: Long)
    fun start()
    fun stop()
    fun release()
}

private class AndroidBellMediaPlayer(private val context: Context) : BellMediaPlayer<Uri> {
    private val player = MediaPlayer()

    override fun configure(source: Uri, looping: Boolean) {
        setAlarmAttributes()
        player.setDataSource(context, source)
        player.isLooping = looping
    }

    override fun configureCustom(file: File, looping: Boolean) {
        setAlarmAttributes()
        // MediaPlayer keeps its own descriptor. Deleting the path after open is safe.
        FileInputStream(file).use { player.setDataSource(it.fd) }
        player.isLooping = looping
    }

    private fun setAlarmAttributes() {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        player.setAudioAttributes(attributes)
    }

    override fun setVolume(leftGain: Float, rightGain: Float) {
        player.setVolume(leftGain, rightGain)
    }

    override fun setOnPreparedListener(listener: () -> Unit) {
        player.setOnPreparedListener { listener() }
    }

    override fun setOnSeekCompleteListener(listener: () -> Unit) {
        player.setOnSeekCompleteListener { listener() }
    }

    override fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean) {
        player.setOnErrorListener { _, what, extra -> listener(what, extra) }
    }

    override fun setOnCompletionListener(listener: () -> Unit) {
        player.setOnCompletionListener { listener() }
    }

    override fun prepareAsync() {
        player.prepareAsync()
    }

    override fun seekTo(positionMillis: Long) {
        player.seekTo(positionMillis, MediaPlayer.SEEK_CLOSEST)
    }

    override fun start() {
        player.start()
    }

    override fun stop() {
        player.stop()
    }

    override fun release() {
        player.release()
    }
}

internal class MediaPlayerBellAudioPlayer<K : Any, S : Any>(
    private val sourceKeys: List<K>,
    private val resolveSource: (K) -> S?,
    private val createPlayer: () -> BellMediaPlayer<S>,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val awaitPlayback: suspend (Long, CompletableDeferred<Unit>) -> Unit = { durationMillis, earlyEnd ->
        if (durationMillis > 0L) {
            withTimeoutOrNull(durationMillis) {
                earlyEnd.await()
            }
        }
    },
    private val onLogWarning: (String, Throwable) -> Unit = { message, error ->
        Log.w("BellAudioPlayer", message, error)
    }
) : BellAudioPlayer {

    private class Candidate<S : Any>(
        val durationMillis: Long,
        val startOffsetMillis: Long = 0L,
        val isCustom: Boolean = false,
        val configure: BellMediaPlayer<S>.() -> Unit
    )

    private enum class StartAttempt {
        STARTED,
        SKIPPED,
        FAILED
    }

    override suspend fun play(
        spec: BellPlaybackSpec,
        onReadyToStart: suspend () -> Boolean,
        canStartNow: () -> Boolean,
        onStarted: () -> Unit
    ): BellAudioPlayResult = withContext(ioDispatcher) {
        var readyConfirmed = false
        val gain = bellVolumePercentToGain(spec.volumePercent)
        val playbackJob = currentCoroutineContext().job
        val candidates = candidates(spec).iterator()
        while (true) {
            playbackJob.ensureActive()
            if (!candidates.hasNext()) break
            val candidate = candidates.next()
            playbackJob.ensureActive()
            val rawPlayer = try {
                createPlayer()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onLogWarning("오디오 재생기를 생성하지 못했습니다.", error)
                continue
            }

            val guarded = GuardedPlayer(rawPlayer)
            val releaseOnCancel = launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    guarded.release()
                }
            }
            try {
                playbackJob.ensureActive()
                if (!preparePlayer(guarded, candidate, gain)) continue
                playbackJob.ensureActive()

                if (!readyConfirmed) {
                    if (!onReadyToStart()) {
                        return@withContext BellAudioPlayResult.SKIPPED_BEFORE_START
                    }
                    readyConfirmed = true
                }

                val attempt = try {
                    guarded.startIfAllowed {
                        playbackJob.ensureActive()
                        canStartNow()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    onLogWarning("오디오 재생을 시작하지 못했습니다.", error)
                    StartAttempt.FAILED
                }
                when (attempt) {
                    StartAttempt.STARTED -> {
                        onStarted()
                        awaitPlayback(candidate.durationMillis, guarded.earlyEnd)
                        return@withContext if (candidate.isCustom && guarded.hasError) {
                            BellAudioPlayResult.FAILED_AFTER_START
                        } else {
                            BellAudioPlayResult.PLAYED
                        }
                    }
                    StartAttempt.SKIPPED -> {
                        return@withContext BellAudioPlayResult.SKIPPED_BEFORE_START
                    }
                    StartAttempt.FAILED -> continue
                }
            } finally {
                guarded.release()
                releaseOnCancel.cancel()
            }
        }
        BellAudioPlayResult.UNAVAILABLE
    }

    private fun candidates(spec: BellPlaybackSpec): Sequence<Candidate<S>> = sequence {
        val custom = spec.source as? BellAudioSource.CustomFile
        if (custom != null) {
            yield(
                Candidate(
                    durationMillis = spec.durationMillis.coerceAtMost(MAX_PLAYBACK_DURATION_MILLIS),
                    startOffsetMillis = spec.startOffsetMillis,
                    isCustom = true
                ) { configureCustom(custom.file, looping = spec.looping) }
            )
            if (spec.customFallback == BellAudioFallback.NONE) return@sequence
        }

        val defaultSpec = if (custom == null) spec else BellPlaybackSpec()
        for (key in sourceKeys) {
            val source = try {
                resolveSource(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onLogWarning("기본 오디오 소스를 조회하지 못했습니다.", error)
                null
            } ?: continue
            yield(Candidate(defaultSpec.durationMillis) { configure(source, looping = defaultSpec.looping) })
        }
    }

    private suspend fun preparePlayer(
        guarded: GuardedPlayer<S>,
        candidate: Candidate<S>,
        gain: Float
    ): Boolean = try {
        guarded.prepare(candidate.configure) &&
            guarded.prepared.await() &&
            (candidate.startOffsetMillis <= 0L ||
                (guarded.seekTo(candidate.startOffsetMillis) && guarded.seekCompleted.await())) &&
            guarded.applyGain(gain)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onLogWarning("오디오를 준비하지 못했습니다.", error)
        false
    }

    private class GuardedPlayer<S : Any>(private val player: BellMediaPlayer<S>) {
        private val lock = Any()
        private var started = false
        private var released = false
        private var failed = false

        val prepared = CompletableDeferred<Boolean>()
        val seekCompleted = CompletableDeferred<Boolean>()
        val earlyEnd = CompletableDeferred<Unit>()
        val hasError: Boolean get() = synchronized(lock) { failed }

        fun prepare(configure: BellMediaPlayer<S>.() -> Unit): Boolean = synchronized(lock) {
            if (released) return false
            player.configure()
            player.setOnPreparedListener { prepared.complete(true) }
            player.setOnSeekCompleteListener { seekCompleted.complete(true) }
            player.setOnErrorListener { _, _ ->
                synchronized(lock) {
                    if (released) return@setOnErrorListener true
                    failed = true
                }
                prepared.complete(false)
                seekCompleted.complete(false)
                earlyEnd.complete(Unit)
                true
            }
            player.setOnCompletionListener { earlyEnd.complete(Unit) }
            player.prepareAsync()
            true
        }

        fun seekTo(positionMillis: Long): Boolean = synchronized(lock) {
            if (released || failed) return false
            player.seekTo(positionMillis)
            true
        }

        fun applyGain(gain: Float): Boolean = synchronized(lock) {
            if (released || failed) return false
            player.setVolume(gain, gain)
            !failed
        }

        fun startIfAllowed(canStartNow: () -> Boolean): StartAttempt = synchronized(lock) {
            if (!canStartNow()) return StartAttempt.SKIPPED
            if (released || failed) return StartAttempt.FAILED
            player.start()
            started = true
            StartAttempt.STARTED
        }

        fun release() = synchronized(lock) {
            if (released) return
            released = true
            if (started) {
                try {
                    player.stop()
                } catch (_: RuntimeException) {
                    // Player may already be stopped or in an error state during teardown.
                }
            }
            try {
                player.release()
            } catch (_: RuntimeException) {
                // Best-effort release.
            }
        }
    }
}

internal fun createAndroidBellAudioPlayer(
    context: Context,
    audioDispatcher: CoroutineDispatcher
): BellAudioPlayer =
    MediaPlayerBellAudioPlayer(
        sourceKeys = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE),
        resolveSource = { type -> RingtoneManager.getDefaultUri(type) },
        createPlayer = { AndroidBellMediaPlayer(context) },
        ioDispatcher = audioDispatcher
    )
