package com.mksdr.tajonggak

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val DEFAULT_PLAYBACK_DURATION_MILLIS = 5_000L

internal data class BellPlaybackSpec(
    val durationMillis: Long = DEFAULT_PLAYBACK_DURATION_MILLIS
)

internal enum class BellAudioPlayResult {
    PLAYED,
    SKIPPED_BEFORE_START,
    UNAVAILABLE
}

internal interface BellAudioPlayer {
    /**
     * Prepares and plays audio according to [spec].
     *
     * [onReadyToStart] runs after preparation succeeds and immediately before audio output starts.
     * Returning `false` aborts playback cleanly without starting audio or falling back to other sources.
     *
     * [canStartNow] is rechecked immediately before invoking `MediaPlayer.start()` on both the
     * primary source (after [onReadyToStart]) and any fallback source.
     *
     * Implementations must stop and release underlying resources before returning or propagating
     * [CancellationException].
     */
    suspend fun play(
        spec: BellPlaybackSpec = BellPlaybackSpec(),
        onReadyToStart: suspend () -> Boolean,
        canStartNow: () -> Boolean = { true }
    ): BellAudioPlayResult
}

internal interface BellMediaPlayer<S : Any> {
    fun configure(source: S, looping: Boolean)
    fun setOnPreparedListener(listener: () -> Unit)
    fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean)
    fun setOnCompletionListener(listener: () -> Unit)
    fun prepareAsync()
    fun start()
    fun stop()
    fun release()
}

private class AndroidBellMediaPlayer(private val context: Context) : BellMediaPlayer<Uri> {
    private val player = MediaPlayer()

    override fun configure(source: Uri, looping: Boolean) {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        player.setAudioAttributes(attributes)
        player.setDataSource(context, source)
        player.isLooping = looping
    }

    override fun setOnPreparedListener(listener: () -> Unit) {
        player.setOnPreparedListener { listener() }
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

    private enum class StartAttempt {
        STARTED,
        SKIPPED,
        FAILED
    }

    override suspend fun play(
        spec: BellPlaybackSpec,
        onReadyToStart: suspend () -> Boolean,
        canStartNow: () -> Boolean
    ): BellAudioPlayResult = withContext(ioDispatcher) {
        var readyConfirmed = false
        for (sourceKey in sourceKeys) {
            currentCoroutineContext().ensureActive()
            val resolved = try {
                resolveSource(sourceKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RuntimeException) {
                onLogWarning("기본 오디오 소스를 조회하지 못했습니다.", error)
                null
            } ?: continue

            val rawPlayer = try {
                createPlayer()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onLogWarning("오디오 재생기를 생성하지 못했습니다.", error)
                null
            } ?: continue

            val guarded = GuardedPlayer(rawPlayer)
            val earlyEnd = CompletableDeferred<Unit>()
            val completionHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
                if (cause != null) {
                    guarded.release()
                }
            }
            try {
                val prepared = preparePlayer(guarded, resolved, earlyEnd)
                if (!prepared) {
                    continue
                }
                currentCoroutineContext().ensureActive()

                if (!readyConfirmed) {
                    val allowed = onReadyToStart()
                    if (!allowed) {
                        return@withContext BellAudioPlayResult.SKIPPED_BEFORE_START
                    }
                    readyConfirmed = true
                }
                if (!canStartNow()) {
                    return@withContext BellAudioPlayResult.SKIPPED_BEFORE_START
                }

                currentCoroutineContext().ensureActive()
                val attempt = try {
                    guarded.startIfAllowed(canStartNow)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    onLogWarning("오디오 재생을 시작하지 못했습니다.", error)
                    StartAttempt.FAILED
                }
                when (attempt) {
                    StartAttempt.STARTED -> {
                        awaitPlayback(spec.durationMillis, earlyEnd)
                        return@withContext BellAudioPlayResult.PLAYED
                    }
                    StartAttempt.SKIPPED -> {
                        return@withContext BellAudioPlayResult.SKIPPED_BEFORE_START
                    }
                    StartAttempt.FAILED -> {
                        currentCoroutineContext().ensureActive()
                        continue
                    }
                }
            } finally {
                completionHandle.dispose()
                guarded.release()
            }
        }
        BellAudioPlayResult.UNAVAILABLE
    }

    private suspend fun preparePlayer(
        guarded: GuardedPlayer<S>,
        source: S,
        earlyEnd: CompletableDeferred<Unit>
    ): Boolean = try {
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                guarded.release()
            }
            val configured = guarded.prepare(
                source = source,
                onPrepared = {
                    if (cont.isActive) cont.resume(true)
                },
                onError = { _, _ ->
                    if (cont.isActive) {
                        cont.resume(false)
                    } else {
                        earlyEnd.complete(Unit)
                    }
                    true
                },
                onCompletion = {
                    earlyEnd.complete(Unit)
                }
            )
            if (!configured && cont.isActive) {
                cont.resume(false)
            }
        }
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

        val isReleased: Boolean
            get() = synchronized(lock) { released }

        fun prepare(
            source: S,
            onPrepared: () -> Unit,
            onError: (what: Int, extra: Int) -> Boolean,
            onCompletion: () -> Unit
        ): Boolean = synchronized(lock) {
            if (released) return false
            player.configure(source, looping = true)
            player.setOnPreparedListener {
                if (!isReleased) onPrepared()
            }
            player.setOnErrorListener { what, extra ->
                if (isReleased) true else onError(what, extra)
            }
            player.setOnCompletionListener {
                if (!isReleased) onCompletion()
            }
            player.prepareAsync()
            true
        }

        fun startIfAllowed(canStartNow: () -> Boolean): StartAttempt = synchronized(lock) {
            if (released) return StartAttempt.FAILED
            if (!canStartNow()) return StartAttempt.SKIPPED
            player.start()
            started = true
            StartAttempt.STARTED
        }

        fun release() = synchronized(lock) {
            if (released) return
            released = true
            val wasStarted = started
            started = false
            if (wasStarted) {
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

internal fun createAndroidBellAudioPlayer(context: Context): BellAudioPlayer =
    MediaPlayerBellAudioPlayer(
        sourceKeys = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE),
        resolveSource = { type -> RingtoneManager.getDefaultUri(type) },
        createPlayer = { AndroidBellMediaPlayer(context) }
    )
