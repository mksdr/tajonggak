package com.mksdr.tajonggak

import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal enum class AudioPreviewState {
    IDLE,
    PREPARING,
    PLAYING,
    FAILED,
    BLOCKED_BY_SCHEDULED_PLAYBACK
}

internal class AudioPreviewPlayer(
    private val audioPlayer: BellAudioPlayer,
    private val coordinator: PlaybackCoordinator,
    private val scope: CoroutineScope,
    private val onLogError: (Throwable) -> Unit = { error ->
        Log.w("AudioPreviewPlayer", "음원을 미리 듣지 못했습니다.", error)
    }
) {
    private val lock = Any()
    private val previewState = MutableStateFlow(AudioPreviewState.IDLE)
    val state = previewState.asStateFlow()
    private var current: Job? = null

    fun play(
        file: File,
        startOffsetMillis: Long = 0L,
        durationMillis: Long = DEFAULT_PLAYBACK_DURATION_MILLIS,
        volumePercent: Int = DEFAULT_BELL_VOLUME
    ) {
        val spec = BellPlaybackSpec(
            source = BellAudioSource.CustomFile(file),
            startOffsetMillis = startOffsetMillis,
            durationMillis = durationMillis,
            volumePercent = volumePercent,
            customFallback = BellAudioFallback.NONE
        )
        val request = synchronized(lock) {
            if (previewState.value == AudioPreviewState.BLOCKED_BY_SCHEDULED_PLAYBACK) {
                val previousReset = current
                current = null
                previousReset?.cancel()
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext.job
                val result = try {
                    coordinator.playPreview {
                        audioPlayer.play(
                            spec = spec,
                            onReadyToStart = { true },
                            onStarted = { updateState(owner, AudioPreviewState.PLAYING) }
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    onLogError(error)
                    BellAudioPlayResult.UNAVAILABLE
                }
                updateState(
                    owner,
                    if (result == BellAudioPlayResult.PLAYED) AudioPreviewState.IDLE else AudioPreviewState.FAILED
                )
            }

            val scheduledFinished = coordinator.registerPreview(job)
            if (scheduledFinished != null) {
                job.cancel()
                val reset = scope.launch(start = CoroutineStart.LAZY) {
                    scheduledFinished.await()
                }
                current = reset
                previewState.value = AudioPreviewState.BLOCKED_BY_SCHEDULED_PLAYBACK
                reset.invokeOnCompletion {
                    synchronized(lock) {
                        if (current === reset) {
                            current = null
                            previewState.value = AudioPreviewState.IDLE
                        }
                    }
                }
                return@synchronized reset
            }
            current = job
            previewState.value = AudioPreviewState.PREPARING
            job.invokeOnCompletion { cause ->
                coordinator.unregisterPreview(job)
                synchronized(lock) {
                    if (current === job) {
                        current = null
                        if (cause != null) previewState.value = AudioPreviewState.IDLE
                    }
                }
            }
            job
        }
        request.start()
    }

    fun stop() {
        val job = synchronized(lock) {
            previewState.value = AudioPreviewState.IDLE
            current.also { current = null }
        }
        job?.cancel()
    }

    private fun updateState(job: Job, state: AudioPreviewState) {
        synchronized(lock) {
            if (current === job) previewState.value = state
        }
    }
}
